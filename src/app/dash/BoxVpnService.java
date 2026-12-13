package app.dash;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class BoxVpnService extends VpnService {
    public static final String ACTION_START = "app.dash.START";
    public static final String ACTION_STOP = "app.dash.STOP";
    public static final String ACTION_PAUSE = "app.dash.PAUSE";
    public static final String ACTION_SWITCH = "app.dash.SWITCH";
    /** Re-read the locked apps: hold, update or drop the lock while the VPN is off. */
    public static final String ACTION_LOCK = "app.dash.LOCK";
    private static final long PAUSE_MS = 5 * 60 * 1000L;
    private static final String CHANNEL = "vpn";
    private static final String CHANNEL_LOCK = "lock";
    private static final String CHANNEL_ALERT = "alert";
    static final int NOTIFY_ID = 1;
    private static final int ALERT_ID = 3;

    private volatile boolean running;
    private volatile boolean stopping;
    private ScheduledExecutorService exec;
    private ScheduledFuture<?> pendingReeval;
    private boolean pendingRetry;
    private ScheduledFuture<?> periodic;
    private ScheduledFuture<?> statusTask;

    private ParcelFileDescriptor tunPfd;
    /** Lock: an interface that takes only the locked apps and never passes a packet on. */
    private ParcelFileDescriptor lockPfd;
    private int lockedCount;
    private volatile boolean revoked, destroying;
    private volatile Process helper;
    private volatile Process xrayProc;
    private String xrayConfig;
    private OutputStream helperIn;
    private LocalSocket bindSocket;
    private LocalServerSocket server;
    private String sockPath;

    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback defaultCb;
    private ConnectivityManager.NetworkCallback allCb;
    private volatile Network defaultNet;
    private volatile Network underlying;
    private volatile boolean validated;
    private String lastIfaceLine = "";

    private Prefs prefs;
    private volatile Clash clash;

    /** Clash API of the running core, null when stopped. */
    Clash clashApi() { return running ? clash : null; }
    private List<Server> servers = new ArrayList<>();
    private final Map<String, Server> byTag = new HashMap<>();
    private boolean hasRegular, hasLte;
    private volatile String activeGroup = "";
    static volatile BoxVpnService instance;

    /* ---------- lifecycle ---------- */

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (prefs == null) prefs = new Prefs(this);
        String action = intent == null ? null : intent.getAction();
        // restarted by the system after its process was killed: bring back what was there
        if (action == null) action = !running && prefs.lockIdle() ? ACTION_LOCK : ACTION_START;
        if (ACTION_LOCK.equals(action)) {
            refreshLock();
            return START_STICKY;
        }
        if (ACTION_PAUSE.equals(action)) {
            pause();
            return START_STICKY;
        }
        if (ACTION_SWITCH.equals(action)) {
            if (running) switchNext();
            else if (AppState.pausedUntil == 0 && lockPfd == null) stopSelf();
            return START_STICKY;
        }
        cancelPause();
        if (ACTION_STOP.equals(action)) {
            boolean wasRunning = running;
            stopVpn("Отключено");
            if (AppState.vpn != AppState.OFF) {
                AppState.vpn = AppState.OFF;
                AppState.changed();
            }
            if (!wasRunning) idle(); // stopVpn already did it otherwise
            return lockPfd == null ? START_NOT_STICKY : START_STICKY;
        }
        startForeground(NOTIFY_ID, notification("Подключение…"));
        if (!running) startVpn();
        return START_STICKY;
    }

    @Override
    public void onRevoke() {
        // another VPN took over or the user turned Dash off in system settings: the lock cannot stay
        revoked = true;
        boolean wasLocked = lockPfd != null || running && !prefs.lockedApps().isEmpty();
        unlock();
        cancelPause();
        if (running) stopVpn("VPN отключён системой");
        else idle();
        if (wasLocked) alertUnlocked();
    }

    @Override
    public void onDestroy() {
        instance = null;
        destroying = true;
        cancelPause();
        unlock();
        // the system destroyed the service while connected (memory, battery saver): say so in the journal
        stopVpn(running && !stopping ? "Служба VPN остановлена системой" : null);
        super.onDestroy();
    }

    private void startVpn() {
        subPending = subQueued = false;
        running = true;
        stopping = false;
        revoked = false;
        prefs = new Prefs(this);
        prefs.lockIdle(false);
        // the tunnel takes a few seconds: until then the locked apps stay closed
        lock();
        instance = this;
        VpnControl.init(this);
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        exec = Executors.newSingleThreadScheduledExecutor();
        startTicker();
        AppState.vpn = AppState.CONNECTING;
        AppState.error = "";
        AppState.phase = "Загрузка подписки";
        AppState.serverName = "";
        AppState.ping = -1;
        AppState.changed();
        exec.execute(new Runnable() {
            @Override public void run() {
                try {
                    boot();
                } catch (Throwable t) {
                    AppState.log("Ошибка запуска: " + t);
                    fail(t.getMessage() == null ? t.toString() : t.getMessage());
                }
            }
        });
    }

    private void fail(String message) {
        if (!running) return; // stopped by the user: not an error
        AppState.error = message;
        stopVpn("Отключено: " + message);
        AppState.error = message;
        AppState.changed();
    }

    /** State writes from background tasks: ignored once the VPN was stopped. */
    private synchronized boolean setVpn(int s) {
        if (!running) return false;
        if (s == AppState.ON) {
            recovery.online(android.os.SystemClock.elapsedRealtime());
            if (pendingRetry && pendingReeval != null) {
                pendingReeval.cancel(false);
                pendingReeval = null;
                pendingRetry = false;
            }
        }
        AppState.vpn = s;
        if (s == AppState.ON && subPending) queueSubCheck();
        return true;
    }

    private void stopVpn(String reason) {
        stopVpn(reason, false);
    }

    /** keepService: the pause, the service stays in the foreground with its notification. */
    private synchronized void stopVpn(String reason, boolean keepService) {
        if (!running) return;
        running = false;
        stopping = true;
        if (reason != null) AppState.log(reason);
        if (exec != null) exec.shutdownNow();
        if (ticker != null) ticker.shutdownNow();
        if (helperIn != null) {
            try {
                helperIn.write("stop\n".getBytes());
                helperIn.flush();
            } catch (Exception ignored) {
            }
        }
        final Process p = helper;
        if (p != null) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        Thread.sleep(2500);
                    } catch (InterruptedException ignored) {
                    }
                    p.destroy();
                }
            }).start();
        }
        helper = null;
        helperIn = null;
        final Process xp = xrayProc;
        xrayProc = null;
        if (xp != null) xp.destroy(); // no waiting here: this runs on the main thread
        closeServer();
        // the lock replaces the tunnel in place, so the locked apps see no gap between the two
        if (!destroying && !revoked) lock();
        if (tunPfd != null) {
            try {
                tunPfd.close();
            } catch (Exception ignored) {
            }
            tunPfd = null;
        }
        unregisterNetwork();
        AppState.vpn = AppState.OFF;
        AppState.regularBlocked = false;
        AppState.switching = false;
        AppState.serverName = "";
        AppState.ping = -1;
        AppState.changed();
        if (keepService) return;
        idle();
    }

    /* ---------- lock: apps that must never go online without the VPN ---------- */

    /**
     * Holds an interface for the locked apps only and never reads it: their packets go nowhere,
     * other apps keep the plain network. Replaces the previous interface of this service in place.
     * false when there is nothing to lock (no apps, no VPN permission) — any old lock is dropped then.
     */
    private synchronized boolean lock() {
        if (prefs == null) prefs = new Prefs(this);
        Set<String> apps = prefs.lockedApps();
        if (apps.isEmpty() || destroying || revoked || VpnService.prepare(this) != null) {
            unlock();
            return false;
        }
        Builder b = new Builder();
        b.setSession(getString(R.string.app_name));
        b.setMtu(1500);
        b.addAddress("172.19.0.1", 30);
        b.addAddress("fdfe:dcba:9876::1", 126);
        b.addRoute("0.0.0.0", 0);
        b.addRoute("::", 0);
        b.addDnsServer("172.19.0.2");
        int n = 0;
        for (String pkg : apps) {
            if (pkg.equals(getPackageName())) continue;
            try {
                b.addAllowedApplication(pkg);
                n++;
            } catch (Exception ignored) {
                // app was uninstalled
            }
        }
        // with no allowed app at all the interface would take every app
        if (n == 0) {
            unlock();
            return false;
        }
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false);
        Intent open = new Intent(this, MainActivity.class);
        b.setConfigureIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        ParcelFileDescriptor fd = null;
        try {
            fd = b.establish();
        } catch (Exception e) {
            AppState.log("Замок: " + e.getMessage());
        }
        if (fd == null) {
            AppState.log("Замок: система не дала создать VPN");
            unlock();
            return false;
        }
        // no underlying network: the locked apps see a connection that is down, not a slow one
        setUnderlyingNetworks(new Network[0]);
        ParcelFileDescriptor old = lockPfd;
        lockPfd = fd;
        if (old != null) {
            try {
                old.close();
            } catch (Exception ignored) {
            }
        }
        if (n != lockedCount) AppState.log("Только через VPN: " + n + " прил.");
        lockedCount = n;
        return true;
    }

    private synchronized void unlock() {
        if (lockPfd == null) return;
        try {
            lockPfd.close();
        } catch (Exception ignored) {
        }
        lockPfd = null;
        lockedCount = 0;
    }

    /** VPN off and not paused: stay in the foreground with the lock, or go away. */
    private void idle() {
        if (lockPfd != null && !destroying && !revoked) {
            prefs.lockIdle(true);
            startForeground(NOTIFY_ID, lockNotification());
        } else {
            if (prefs != null && !destroying) prefs.lockIdle(false);
            stopForeground(true);
            stopSelf();
        }
    }

    private void refreshLock() {
        revoked = false;
        if (running) {
            // started with startForegroundService: the notification has to be posted again
            synchronized (this) {
                lastNotif = "";
                if (tunPfd == null) lock();
            }
            startForeground(NOTIFY_ID, notification("Подключение…"));
            return;
        }
        if (AppState.pausedUntil > 0) {
            startForeground(NOTIFY_ID, pauseNotification());
            lock();
            return;
        }
        startForeground(NOTIFY_ID, lockNotification());
        lock();
        idle();
    }

    private Notification lockNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_LOCK) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_LOCK, "Только через VPN", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        return new Notification.Builder(this, CHANNEL_LOCK)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("VPN выключен")
                .setContentText(lockedCount > 0 ? "Закрыто приложений: " + lockedCount : "Приложения закрыты")
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(action("Подключить", ACTION_START, 5))
                .build();
    }

    private void alertUnlocked() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_ALERT) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ALERT, "Предупреждения", NotificationManager.IMPORTANCE_HIGH));
        }
        Intent open = new Intent(this, MainActivity.class);
        nm.notify(ALERT_ID, new Notification.Builder(this, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Замок снят")
                .setContentText("VPN занял другой — закрытые приложения видят сеть")
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build());
    }

    /* ---------- boot ---------- */

    private static final long SUB_REFRESH_MS = 12 * 3600 * 1000L;
    private static final long SUB_CHECK_EVERY_MIN = 30;
    private ScheduledFuture<?> subTask;
    private boolean subPending;
    private boolean subQueued;

    /** Keep the existing tunnel up for a manual refresh. */
    synchronized boolean requestSubscriptionRefresh() {
        if (!running || AppState.vpn != AppState.ON) return false;
        queueSubCheck();
        return true;
    }

    private synchronized void queueSubCheck() {
        if (!running || subQueued || exec == null || exec.isShutdown()) return;
        subQueued = true;
        exec.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (checkSub()) return;
                } catch (Exception ignored) {
                    AppState.log("Не удалось проверить подписки");
                }
                finishSubCheck();
            }
        });
    }
    private File rulesDir;
    private String serversSig = "";

    private static boolean hasUsableServer(List<Server> list) {
        for (Server server : list) if (server.group != Server.EXCLUDED) return true;
        return false;
    }

    private void boot() throws Exception {
        rulesDir = new File(getFilesDir(), "rules");
        copyRules(rulesDir);

        // Subscriptions
        List<String> urls = prefs.subUrls();
        if (urls.isEmpty()) throw new Exception("Добавьте ссылку на подписку");
        registerNetwork();
        Thread wl = new Thread(new Runnable() {
            @Override public void run() { probeWl(false); }
        }, "wl-probe");
        wl.start();
        List<Subs.Entry> entries = savedSubs(urls);
        List<String> warnings = new ArrayList<>();
        List<String> stubs = new ArrayList<>();
        List<Server> merged = null;
        boolean bootstrap = false;
        if (entries == null && !"wifi".equals(AppState.net)) {
            // An old copy, a partial subscription set or a pasted key may be
            // enough to reach the panel. Only consider currently enabled servers.
            List<Subs.Entry> saved = Subs.cached(prefs);
            if (!saved.isEmpty()) {
                wl.join();
                if (!running) return;
                if (AppState.wl == AppState.WL_ON) {
                    merged = Subs.arrange(Subs.merge(saved, warnings, stubs), prefs);
                    if (hasUsableServer(merged)) {
                        entries = saved;
                        bootstrap = true;
                    } else {
                        warnings.clear();
                        stubs.clear();
                        merged = null;
                    }
                }
            }
        }
        final boolean fromCache = entries != null;
        if (fromCache) {
            AppState.log(bootstrap ? "Белые списки — сначала подключение по сохранённым серверам"
                    : "Используется сохранённая копия подписки");
        } else {
            // First installation has no tunnel yet. Try the original link once.
            AppState.phase = urls.size() > 1 ? "Загрузка подписок (" + urls.size() + ")" : "Загрузка подписки";
            AppState.changed();
            entries = loadSubs(urls, java.util.Collections.singletonList(null), null, probeGeneration);
        }
        if (!running) return;
        if (merged == null) merged = Subs.arrange(Subs.merge(entries, warnings, stubs), prefs);
        for (String st : stubs) AppState.log("Вместо серверов заглушка — " + st);
        if (!merged.isEmpty() && !hasUsableServer(merged)) throw new Exception("Все серверы отключены. Включите хотя бы один в списке серверов");
        if (merged.isEmpty()) {
            if (!stubs.isEmpty()) throw new Exception("Сервис подписки вместо серверов прислал заглушку: " + stubs.get(0));
            if (wl.isAlive()) wl.join();
            if (AppState.wl == AppState.WL_ON)
                throw new Exception("Нет сохранённых серверов. Загрузите подписку по Wi-Fi или добавьте рабочий ключ VPN");
            throw new Exception("Не удалось скачать подписку. Проверьте ссылку и интернет");
        }
        if (!fromCache) markSubs(entries, urls.size());
        applyServers(merged, warnings);
        if (!running) return;

        if (wl.isAlive()) {
            AppState.phase = "Проверка белых списков";
            AppState.changed();
            wl.join();
        }
        if (!running) return;

        startServer();
        startCore();
        boolean anyHttp = false;
        for (String u : urls) anyHttp |= Subs.isHttp(u);
        if (anyHttp) {
            subTask = exec.scheduleWithFixedDelay(new Runnable() {
                @Override public void run() { queueSubCheck(); }
            }, SUB_CHECK_EVERY_MIN, SUB_CHECK_EVERY_MIN, TimeUnit.MINUTES);
            boolean partial = !fromCache && (entries.size() != urls.size() || Subs.anyStale(entries));
            if (bootstrap || (partial && AppState.wl == AppState.WL_ON)
                    || (fromCache && AppState.vpn == AppState.WAITING && AppState.wl != AppState.WL_NONET)) {
                prefs.resetSubUpdated();
                queueSubCheck();
            }
        }
    }

    /**
     * Saved copies of all subscriptions when they were downloaded less than SUB_REFRESH_MS ago, else null.
     * Connecting then does not wait for the download; the periodic check refreshes them.
     * Adding, removing or manually refreshing a subscription resets the time, so those always download.
     */
    private List<Subs.Entry> savedSubs(List<String> urls) {
        long age = System.currentTimeMillis() - prefs.subUpdated();
        if (age < 0 || age >= SUB_REFRESH_MS) return null;
        List<Subs.Entry> out = new ArrayList<>();
        for (String url : urls) {
            Subs.Entry e = new Subs.Entry();
            e.url = url;
            e.name = Subs.label(prefs, url);
            e.body = Subs.isHttp(url) ? prefs.subCache(url) : url;
            if (e.body.isEmpty()) return null;
            if (Subs.isHttp(url) && !prefs.hasSubInfo(url)) return null; // saved before traffic info was kept
            out.add(e);
        }
        return out;
    }

    /**
     * Downloads all subscriptions at once. A link that fails (or answers with a stub while a good copy is saved)
     * falls back to its saved copy, so one broken subscription never breaks the others.
     */
    private List<String> subscriptionRoutes(boolean restricted, Clash c) {
        if (c == null || AppState.vpn != AppState.ON)
            return java.util.Collections.singletonList(restricted ? "dash" : null);
        try {
            String selected = c.now(ConfigBuilder.SELECTOR);
            String current = selected;
            String group = selected;
            if (ConfigBuilder.GROUP_REGULAR.equals(selected) || ConfigBuilder.GROUP_LTE.equals(selected)) {
                current = c.now(selected);
            } else {
                Server s = byTag.get(selected);
                if (s == null) throw new java.io.IOException();
                group = s.group == Server.LTE || (s.both && (prefs.pinned().startsWith("@lte:")
                        || ConfigBuilder.GROUP_LTE.equals(activeGroup))) ? ConfigBuilder.GROUP_LTE : ConfigBuilder.GROUP_REGULAR;
            }
            List<String> members = c.members(group);
            String pin = prefs.pinned();
            Server chosen = byTag.get(current);
            if (chosen != null && chosen.inProfile(pin)) members.retainAll(Speed.profileMembers(servers, pin));
            return SubRoutes.plan(restricted, current, members, c.delays(), frozenNow());
        } catch (Exception ignored) {
            return SubRoutes.plan(restricted, "", null, null, null);
        }
    }

    // Workers never modify preferences. Late replies cannot replace a newer subscription.
    private List<Subs.Entry> loadSubs(List<String> urls, final List<String> routes, final Clash core,
                                      final int generation) {
        final ScheduledExecutorService session = exec;
        List<Subs.Entry> out = new ArrayList<>();
        Map<String, java.util.concurrent.FutureTask<SubRoutes.Response>> tasks = new HashMap<>();
        long deadline = android.os.SystemClock.elapsedRealtime() + (core == null ? 30000 : 60000);
        for (final String url : urls) {
            if (!Subs.isHttp(url) || tasks.containsKey(url)) continue;
            java.util.concurrent.FutureTask<SubRoutes.Response> task = new java.util.concurrent.FutureTask<>(
                    new java.util.concurrent.Callable<SubRoutes.Response>() {
                @Override public SubRoutes.Response call() throws Exception {
                    return SubRoutes.download(routes, !Subs.isCleartext(url), new SubRoutes.Request() {
                        @Override public SubRoutes.Response get(String tag) throws Exception {
                            if (!running || session != exec || (core != null && (generation != probeGeneration || core != clash
                                    || AppState.vpn != AppState.ON || (tag == null && AppState.wl == AppState.WL_ON))))
                                throw new InterruptedException();
                            SubRoutes.Response r = new SubRoutes.Response();
                            String login = tag == null ? null : tag + ":" + core.secret();
                            int port = "dash".equals(tag) ? ConfigBuilder.PROBE_PORT : ConfigBuilder.SPEED_PORT;
                            r.body = fetch(url, r.title, login, port);
                            List<Server> parsed = SubParser.parse(r.body, new ArrayList<String>());
                            if (parsed.isEmpty()) throw new java.io.IOException("Нет серверов");
                            r.stale = stubReason(parsed) != null;
                            if (!r.stale && tag != null && !"dash".equals(tag))
                                AppState.log("Подписка загружена через резервный сервер");
                            return r;
                        }
                    });
                }
            });
            tasks.put(url, task);
            new Thread(task, "sub-fetch").start();
        }
        for (String url : urls) {
            Subs.Entry e = new Subs.Entry();
            e.url = url;
            e.name = Subs.label(prefs, url);
            if (!Subs.isHttp(url)) {
                e.body = url;
                out.add(e);
                continue;
            }
            SubRoutes.Response r = null;
            try {
                r = tasks.get(url).get(Math.max(0, deadline - android.os.SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                tasks.get(url).cancel(true);
            }
            if (!running || session != exec || (core != null && (core != clash || generation != probeGeneration))
                    || !prefs.subUrls().contains(url)) continue;
            String cache = prefs.subCache(url);
            e.stale = r == null || r.stale;
            if (r != null && (!e.stale || cache.isEmpty())) {
                if (r.title[0] != null && !r.title[0].isEmpty()) prefs.subName(url, r.title[0]);
                prefs.subInfo(url, r.title[1] == null ? "" : r.title[1]);
                e.name = Subs.label(prefs, url);
            } else if (!prefs.hasSubInfo(url)) prefs.subInfo(url, "");
            if (e.stale) {
                AppState.log("Не удалось обновить подписку" + (cache.isEmpty() ? "" : ", используется сохранённая копия"));
                if (cache.isEmpty() && r == null) continue;
                e.body = cache.isEmpty() ? r.body : cache;
            } else {
                e.body = r.body;
                prefs.subCache(url, e.body);
                AppState.log(e.name + ": подписка загружена");
            }
            out.add(e);
        }
        SubReminder.check(this, prefs);
        return out;
    }

    private static final long SUB_RETRY_MS = 30 * 60 * 1000L;

    /** Everything downloaded: next refresh in 12 hours. Something came from the saved copy: try again in half an hour. */
    private void markSubs(List<Subs.Entry> entries, int expected) {
        if (entries.size() != expected || Subs.anyStale(entries)) prefs.markSubRetry(SUB_REFRESH_MS, SUB_RETRY_MS);
        else prefs.markSubUpdated();
    }

    private static String signature(List<Server> list) {
        StringBuilder sb = new StringBuilder();
        for (Server s : list) {
            sb.append(s.group).append('|').append(s.name).append('|').append(Json.write(s.outbound));
            if (s.xray != null) sb.append('|').append(Json.write(s.xray));
            sb.append('\n');
        }
        return sb.toString();
    }

    private void applyServers(List<Server> parsed, List<String> warnings) throws Exception {
        for (String w : warnings) AppState.log(w);
        int reg = 0, lte = 0, ex = 0;
        for (Server s : parsed) {
            if (s.group == Server.REGULAR) { reg++; if (s.both) lte++; }
            else if (s.group == Server.LTE) lte++;
            else ex++;
        }
        if (reg == 0 && lte == 0) throw new Exception("В подписке нет серверов, которые умеет ядро");
        servers = parsed;
        AppState.servers = parsed;
        AppState.pings.clear();
        byTag.clear();
        for (Server s : servers) {
            s.fingerprint = Quality.fingerprint(s);
            byTag.put(s.tag, s);
        }
        hasRegular = reg > 0;
        hasLte = lte > 0;
        serversSig = signature(servers);
        java.util.Set<String> subNames = new java.util.LinkedHashSet<>();
        for (Server s : servers) subNames.add(s.sub);
        AppState.lastServers = "Серверов: " + servers.size() + " · обычных " + reg + ", LTE " + lte + ", не участвуют " + ex
                + (subNames.size() > 1 ? " · подписок " + subNames.size() : "");
        AppState.log(AppState.lastServers);
        for (Server s : servers) AppState.log(describe(s));
    }

    /** Builds the config, starts the core, picks a server and schedules the periodic checks. */
    private void startCore() throws Exception {
        String group = desiredGroup();
        activeGroup = group;

        String secret = randomHex(16);
        clash = new Clash(secret);
        // A new subscription order can assign the same tag to a different server.
        resetProbes();
        autoTag = null;
        ConfigBuilder.Options opt = new ConfigBuilder.Options();
        opt.dnsFilter = prefs.dnsFilter();
        opt.ruDirect = prefs.ruDirect();
        opt.blockedViaVpn = prefs.blockedVpn();
        opt.directSites = prefs.directSites();
        if (!opt.directSites.isEmpty()) AppState.log("Сайты без VPN: " + opt.directSites.size());
        opt.ruleDir = rulesDir.getAbsolutePath();
        opt.secret = secret;
        opt.initialGroup = group;
        if (prefs.shareProxy()) {
            opt.sharePort = Prefs.SHARE_PORT;
            opt.shareUser = prefs.shareUser();
            opt.sharePass = prefs.sharePass();
            AppState.log("Раздача: прокси на порту " + Prefs.SHARE_PORT + " (" + ShareInfo.addresses() + ")");
        }
        prepareXray();
        String config = ConfigBuilder.build(servers, opt);
        File cfg = new File(getFilesDir(), "config.json");
        FileOutputStream fo = new FileOutputStream(cfg);
        fo.write(config.getBytes("UTF-8"));
        fo.close();

        AppState.phase = "Запуск ядра";
        AppState.changed();
        if (!running) return;
        startXray();
        startHelper(cfg);
        long deadline = System.currentTimeMillis() + 25000;
        while (running && !clash.alive()) {
            if (helper == null) throw new Exception("Ядро не запустилось, подробности в журнале");
            try {
                helper.exitValue();
                throw new Exception("Ядро завершилось при запуске, подробности в журнале");
            } catch (IllegalThreadStateException stillRunning) {
                // keep waiting
            }
            if (System.currentTimeMillis() > deadline) throw new Exception("Ядро не отвечает");
            Thread.sleep(100);
        }
        if (!running) return;

        // Does the core itself reach the internet? Separates "core has no network" from "servers fail".
        new Thread(new Runnable() {
            @Override public void run() {
                AppState.log("Ядро, прямой доступ: ya.ru " + directCheck("https://ya.ru/") + ", gstatic.com " + directCheck(ConfigBuilder.TEST_URL));
            }
        }, "direct-check").start();

        String pinned = prefs.pinned();
        boolean manual = !pinned.isEmpty() && applyPin(pinned);
        if (!manual) {
            AppState.phase = "Поиск самого быстрого сервера (" + groupLabel(group) + ")";
            AppState.changed();
        }
        String working = manual ? group : ensureWorkingGroup(group, true);
        if (working == null) {
            if (!setVpn(AppState.WAITING)) return;
            AppState.phase = AppState.wl == AppState.WL_NONET
                    ? "Нет интернета. Подключение после появления сети"
                    : "Ни один сервер не отвечает. Повторим подключение автоматически";
        } else {
            if (!setVpn(AppState.ON)) return;
            AppState.since = System.currentTimeMillis();
            if (!manual) {
                String currentPin = prefs.pinned();
                if (!currentPin.isEmpty() && !applyPin(currentPin)) prefs.pinned("");
                laterSpeedCheck();
            }
        }
        refreshStatus();
        AppState.changed();

        periodic = exec.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() { safeReevaluate("periodic"); }
        }, 120, 120, TimeUnit.SECONDS);
        if (working == null) retryLater();
        statusTask = exec.scheduleWithFixedDelay(new Runnable() {
            private long lastRefresh;
            @Override public void run() {
                try {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (!allowBenchmark() && now - lastRefresh < 30000) return;
                    refreshStatus();
                    lastRefresh = now;
                } catch (Throwable ignored) {
                }
            }
        }, 5, 5, TimeUnit.SECONDS);
        recovery.answered();
        watchdog = exec.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() {
                try {
                    watch();
                } catch (Throwable ignored) {
                }
            }
        }, 20, 20, TimeUnit.SECONDS);
        coreUp = true;
    }

    /* ---------- watchdog: notice a dead server in seconds, not at the next 3-minute check ---------- */

    private ScheduledFuture<?> watchdog;
    private volatile int pendingWl = WlDecision.UNKNOWN;
    private final Set<String> failedRegular = ConcurrentHashMap.newKeySet();
    private final Recovery recovery = new Recovery();

    private void watch() throws Exception {
        if (!running || clash == null || AppState.vpn != AppState.ON || AppState.switching) return;
        String pt = pinnedTag();
        if (pt != null) {
            watchPinned(pt);
            return;
        }
        String group = activeGroup;
        String auto = autoTag;
        if (auto != null) {
            watchAuto(group, auto);
            return;
        }
        String tag = clash.now(group);
        if (tag.isEmpty()) return;
        int generation = probeGeneration;
        int d = checkedDelay(clash, tag, 5000);
        if (!running || generation != probeGeneration) return;
        if (d > 0) {
            recovery.answered();
            AppState.ping = d;
            AppState.changed();
            maybeLoadCheck(tag);
            if (d >= SLOW_MS && recovery.canOptimize(android.os.SystemClock.elapsedRealtime()) && System.currentTimeMillis() - lastFasterCheck > FASTER_CHECK_EVERY_MS) {
                lastFasterCheck = System.currentTimeMillis();
                Map<String, Integer> delays = clash.testGroup(group, 5000);
                if (generation == probeGeneration) preferFaster(group, delays);
            }
            return;
        }
        int deadCount = recovery.missed(tag);
        Server s = byTag.get(tag);
        AppState.log("Сервер " + (s != null ? s.name : tag) + " не ответил (" + deadCount + ")");
        if (deadCount < 2) return;
        recordQuality(tag, group, sampleKey(tag, group), false, 0, android.os.SystemClock.elapsedRealtime());
        recovery.answered();
        // let the group re-test everything and move to the best live server
        Map<String, Integer> res = clash.groupCheck(group, 5000);
        String now = clash.now(group);
        if (res.isEmpty()) {
            Map<String, Integer> mine = clash.testGroup(group, 4000);
            if (mine.isEmpty()) {
                safeReevaluate("dead");
                return;
            }
            clash.groupCheck(group, 5000);
            now = clash.now(group);
        }
        refreshStatus();
        if (!now.equals(tag)) {
            try {
                clash.closeAll(); // connections stuck on the dead server: reopen through the new one
            } catch (Exception ignored) {
            }
            Server n = byTag.get(now);
            AppState.banner("Сервер перестал отвечать — переключено на " + (n != null ? n.name : now), 2);
        }
    }

    /* ---------- load check: a server can answer pings and still stall every real download ---------- */

    private static final Quality quality = new Quality();

    private String scope(String group) {
        Network n = underlying;
        return n == null ? "" : n.getNetworkHandle() + ":" + group;
    }

    private String sampleKey(String tag, String group) {
        Server s = byTag.get(tag);
        return s == null ? "" : s.key(scope(group));
    }

    private void recordQuality(String tag, String group, String key, boolean ok, int ping, long now) {
        if (key.isEmpty() || !key.equals(sampleKey(tag, group))) return;
        synchronized (quality) {
            quality.record(key, ok, ping, now);
            updateHint(tag, group, key, now, ok);
        }
    }

    private void updateHint(String tag, String group, String key, long now, boolean loaded) {
        String bucket = Quality.bucket(AppState.net, group);
        if (bucket.isEmpty() || !key.equals(sampleKey(tag, group))) return;
        String old = prefs.startHint(bucket);
        String next = quality.updateHint(old, byTag.get(tag), key, now, System.currentTimeMillis(), loaded);
        if (!next.equals(old)) prefs.startHint(bucket, next);
    }

    private boolean fastStart(String group) {
        final String scope = scope(group);
        Server candidate = quality.recent(servers, scope, ConfigBuilder.GROUP_LTE.equals(group),
                android.os.SystemClock.elapsedRealtime());
        if (scope.isEmpty() || !prefs.pinned().isEmpty()) return false;
        if (candidate == null) {
            String bucket = Quality.bucket(AppState.net, group);
            candidate = Quality.remembered(servers, prefs.startHint(bucket),
                    ConfigBuilder.GROUP_LTE.equals(group), System.currentTimeMillis());
        }
        if (candidate == null) return false;
        int generation = probeGeneration;
        Clash c = clash;
        try {
            int delay;
            try {
                delay = c.proxyDelay(candidate.tag, ConfigBuilder.TEST_URL, 900, 1200);
            } catch (Exception unavailable) {
                delay = -1;
            }
            if (!running || c != clash || generation != probeGeneration || !scope.equals(scope(group))
                    || !prefs.pinned().isEmpty()) return false;
            if (delay <= 0 || delay > 500) {
                recordQuality(candidate.tag, group, candidate.key(scope), false, 0, android.os.SystemClock.elapsedRealtime());
                return false;
            }
            c.select(ConfigBuilder.SELECTOR, candidate.tag);
            autoTag = candidate.tag;
            activeGroup = group;
            AppState.group = group;
            AppState.regularBlocked = false;
            AppState.alive = 1;
            AppState.groupSize = countGroup(group);
            AppState.pings.put(candidate.tag, delay);
            AppState.log("Быстрый старт: " + candidate.name + " · " + delay + " мс");
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
    /** How long a server that failed the load check is left out of the automatic choice. */
    private static final long FROZEN_MS = 15 * 60 * 1000L;
    private final Map<String, Long> frozen = new ConcurrentHashMap<>();
    private volatile boolean loadBusy;
    private volatile int loadFails;
    private volatile long lastLoad;
    private volatile String lastLoadTag = "";

    /** Servers that failed the load check recently. */
    private Set<String> frozenNow() {
        long now = System.currentTimeMillis();
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, Long> e : frozen.entrySet()) {
            if (e.getValue() > now) out.add(e.getKey());
            else frozen.remove(e.getKey());
        }
        return out;
    }

    /**
     * Called by the watchdog after the server in use answered (a manual pin is left alone). Every few minutes,
     * and right after the server changes, a small file has to come through it in full. After two failures in a
     * row the server is left out for a while and traffic moves to the best server that passes the same check.
     */
    private void maybeLoadCheck(final String tag) {
        if (loadBusy || speedBusy) return;
        long now = android.os.SystemClock.elapsedRealtime();
        final String pin = prefs.pinned();
        Server current = byTag.get(tag);
        if (!pin.isEmpty() && (current == null || !current.inProfile(pin))) return;
        final String group = pin.isEmpty() ? activeGroup :
                (pin.startsWith("@lte:") ? ConfigBuilder.GROUP_LTE : ConfigBuilder.GROUP_REGULAR);
        final String key = sampleKey(tag, group);
        if (tag.equals(lastLoadTag) && loadFails == 0 && now - lastLoad < quality.interval(key, now)) return;
        final int generation = probeGeneration;
        final int delay = AppState.ping;
        if (!tag.equals(lastLoadTag)) loadFails = 0;
        lastLoad = now;
        lastLoadTag = tag;
        loadBusy = true;
        final Clash c = clash;
        final List<String> profile = pin.isEmpty() ? null : Speed.profileMembers(servers, pin);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    loadCheck(c, group, tag, key, generation, delay, pin, profile);
                } catch (Throwable t) {
                    AppState.log("Проверка загрузки: " + t.getMessage());
                } finally {
                    loadBusy = false;
                }
            }
        }, "load-check").start();
    }

    private void loadCheck(final Clash c, final String group, final String tag, String key, final int generation, int delay, String pin, List<String> profile) throws Exception {
        final String name = nameOf(tag);
        // urltest can return to a stalled server because it still answers pings.
        if (!frozenNow().contains(tag)) {
            boolean loaded = Speed.loads(ConfigBuilder.SPEED_PORT, tag, c.secret());
            if (!running || c != clash || generation != probeGeneration || !tag.equals(lastLoadTag) || !pin.equals(prefs.pinned())) return;
            recordQuality(tag, group, key, loaded, delay, android.os.SystemClock.elapsedRealtime());
            if (loaded) {
                loadFails = 0;
                return;
            }
            AppState.log("Сервер " + name + " отвечает, но обе проверки загрузки не прошли (" + (loadFails + 1) + ")");
            if (++loadFails < 2) return;
            loadFails = 0;
            frozen.put(tag, System.currentTimeMillis() + FROZEN_MS);
        }
        String pick = null;
        List<String> members = profile == null ? c.members(group) : profile;
        Set<String> skip = frozenNow();
        skip.add(tag);
        for (String t : Speed.spares(members, c.delays(), skip)) {
            if (!running || c != clash || generation != probeGeneration || !pin.equals(prefs.pinned())) return;
            boolean passed = Speed.loads(ConfigBuilder.SPEED_PORT, t, c.secret());
            if (!running || c != clash || generation != probeGeneration || !tag.equals(lastLoadTag) || !pin.equals(prefs.pinned())) return;
            if (passed) {
                pick = t;
                break;
            }
            recordQuality(t, group, sampleKey(t, group), false, 0, android.os.SystemClock.elapsedRealtime());
            frozen.put(t, System.currentTimeMillis() + FROZEN_MS);
            AppState.log("Сервер " + nameOf(t) + " тоже не пропускает загрузку");
        }
        final String best = pick;
        exec.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (generation == probeGeneration) applyLoadPick(c, group, tag, name, best, pin);
                } catch (Throwable t) {
                    AppState.log("Проверка загрузки: " + t.getMessage());
                }
            }
        });
    }

    private void applyLoadPick(Clash c, String group, String tag, String name, String best, String pin) throws Exception {
        if (!running || c != clash || AppState.vpn != AppState.ON || AppState.switching
                || !pin.equals(prefs.pinned())) return;
        String inUse = pinnedTag();
        if (pin.isEmpty()) {
            if (!group.equals(activeGroup) || inUse != null) return;
            inUse = autoTag != null ? autoTag : c.now(group);
        }
        if (!tag.equals(inUse) || !tag.equals(lastLoadTag) || !pin.equals(prefs.pinned())) return;
        if (best == null) {
            AppState.banner("Сервер " + name + " почти не пропускает трафик, замены не нашлось", 2);
            return;
        }
        c.select(ConfigBuilder.SELECTOR, best);
        if (pin.isEmpty()) autoTag = best;
        recovery.answered();
        // The spare has just passed the same download check.
        lastLoadTag = best;
        lastLoad = android.os.SystemClock.elapsedRealtime();
        recordQuality(best, group, sampleKey(best, group), true, 0, lastLoad);
        loadFails = 0;
        try {
            c.closeAll(); // connections stuck on the stalled server: reopen through the new one
        } catch (Exception ignored) {
        }
        refreshStatus();
        AppState.banner("Сервер " + name + " не прошёл проверку загрузки на двух адресах — переключено на " + nameOf(best), 2);
    }

    private String nameOf(String tag) {
        Server s = byTag.get(tag);
        return s != null ? s.name : tag;
    }

    /* ---------- automatic choice: move to a clearly faster server ---------- */

    private static final int SLOW_MS = 250;
    private static final long FASTER_CHECK_EVERY_MS = 60000;
    private volatile long lastFasterCheck;

    /**
     * The group keeps its server until its own check every few minutes, even when a much faster one answers.
     * When the fresh results show one at least 150 ms and 1.5 times faster, the group re-tests and re-selects now.
     * Open connections stay where they are; new ones go through the new server.
     */
    private void preferFaster(String group, Map<String, Integer> res) throws Exception {
        if (!running || clash == null || res.isEmpty() || pinnedTag() != null || !group.equals(activeGroup)) return;
        String cur = clash.now(group);
        Integer cd = res.get(cur);
        String bestTag = null;
        int best = Integer.MAX_VALUE;
        for (Map.Entry<String, Integer> e : res.entrySet()) {
            if (e.getValue() < best) {
                best = e.getValue();
                bestTag = e.getKey();
            }
        }
        if (bestTag == null || bestTag.equals(cur)) return;
        if (autoTag != null || AppState.switching || !recovery.canOptimize(android.os.SystemClock.elapsedRealtime())) return;
        if (cd != null && !Recovery.faster(cd, best)) return;
        Server cs = byTag.get(cur), bs = byTag.get(bestTag);
        AppState.log("Есть сервер быстрее: " + (bs != null ? bs.name : bestTag) + " " + best + " мс, сейчас "
                + (cs != null ? cs.name : cur) + " " + (cd != null ? cd + " мс" : "без ответа") + " — перепроверка");
        clash.groupCheck(group, 5000);
        refreshStatus();
    }

    /* ---------- manual server choice ---------- */

    private String pinnedTag() {
        try {
            String sel = clash == null ? "" : clash.now(ConfigBuilder.SELECTOR);
            return byTag.containsKey(sel) && !sel.equals(autoTag) ? sel : null;
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------- speed check: lowest ping is not always fastest ---------- */

    /** The server the speed check picked; selected directly like a manual pin, but it is still automatic choice. */
    private volatile String autoTag;
    private volatile boolean speedBusy;
    private volatile long lastSpeed;
    private volatile int probeGeneration;

    private boolean allowBenchmark() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isInteractive() && !pm.isPowerSaveMode();
    }

    private boolean metered(Network network) {
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        return caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }
    private static final long SPEED_EVERY_MS = 3 * 60 * 1000L;

    /** Runs the speed check a few seconds from now, once the first pings have settled. */
    private void laterSpeedCheck() {
        if (!running || exec == null || exec.isShutdown()) return;
        try {
            exec.schedule(new Runnable() {
                @Override public void run() {
                    try {
                        speedCheck();
                    } catch (Throwable t) {
                        AppState.log("Замер скорости: " + t.getMessage());
                    }
                }
            }, 6, TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    /**
     * Downloads a test file through up to 20 best servers by ping (a quick round, a few at a time), then through
     * the leaders and the current one again one by one, and moves to one that is clearly faster than the current (an overloaded server answers pings quickly but downloads slowly).
     * Runs after connecting and after a network change. The downloads run on their own thread, so the
     * watchdog and network changes are not held up.
     */
    private void speedCheck() throws Exception {
        if (!running || clash == null || AppState.vpn != AppState.ON || AppState.switching || speedBusy || loadBusy
                || autoTag != null || !allowBenchmark() || !recovery.canOptimize(android.os.SystemClock.elapsedRealtime())
                || (lastSpeed != 0 && android.os.SystemClock.elapsedRealtime() - lastSpeed < SPEED_EVERY_MS)) return;
        final Network network = underlying;
        if (network == null) return;
        final int generation = probeGeneration;
        final boolean limited = metered(network);
        if (pinnedTag() != null) return;
        final Clash c = clash;
        final String group = activeGroup;
        final String cur = c.now(group);
        Set<String> skip = frozenNow();
        if (skip.contains(cur)) return;
        final Speed.Alive alive = new Speed.Alive() {
            @Override public boolean ok() {
                return running && c == clash && generation == probeGeneration && network.equals(underlying)
                        && AppState.vpn == AppState.ON && !AppState.switching && autoTag == null
                        && recovery.canOptimize(android.os.SystemClock.elapsedRealtime())
                        && group.equals(activeGroup) && prefs.pinned().isEmpty() && allowBenchmark()
                        && (limited || !metered(network));
            }
        };
        if (!alive.ok()) return;
        final List<String> picks = limited ? Speed.meteredPicks(c.members(group), c.delays(), cur, skip)
                : Speed.picks(c.members(group), c.delays(), cur, skip);
        if (picks.size() < 2) return;
        speedBusy = true;
        lastSpeed = android.os.SystemClock.elapsedRealtime();
        new Thread(new Runnable() {
            @Override public void run() {
                final Map<String, Double> speeds = new HashMap<>();
                try {
                    List<String> fin = picks;
                    if (!limited && picks.size() > Speed.FINALISTS + 1) {
                        // quick round through up to 20 servers, a few at a time; the leaders go on
                        Map<String, Double> q = Speed.quick(picks, ConfigBuilder.SPEED_PORT, c.secret(), alive);
                        if (!alive.ok()) return;
                        fin = Speed.finalists(q, cur);
                        StringBuilder sb = new StringBuilder();
                        for (String t : fin) {
                            if (t.equals(cur) && !q.containsKey(t)) continue;
                            if (sb.length() > 0) sb.append(", ");
                            sb.append(nameOf(t)).append(' ').append(Speed.mbit(q.containsKey(t) ? q.get(t) : 0));
                        }
                        AppState.log("Скорость, быстрый замер " + q.size() + " серверов, лучшие: " + sb);
                        if (fin.size() < 2) return;
                    }
                    for (String t : fin) {
                        if (!alive.ok()) return;
                        double v = Speed.measure(ConfigBuilder.SPEED_PORT, t, c.secret(), limited);
                        if (!alive.ok()) return;
                        synchronized (quality) {
                            String key = sampleKey(t, group);
                            long measured = android.os.SystemClock.elapsedRealtime();
                            quality.speed(key, v, measured);
                            if (v > 0 && v < 1) updateHint(t, group, key, measured, false);
                        }
                        speeds.put(t, v);
                        Server s = byTag.get(t);
                        AppState.log("Скорость: " + (s != null ? s.name : t) + " — " + Speed.mbit(v));
                    }
                    final String best = Speed.faster(speeds, cur);
                    if (best == null) return;
                    exec.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                if (alive.ok()) applySpeedPick(c, group, cur, best, speeds.get(best));
                            } catch (Throwable t) {
                                AppState.log("Замер скорости: " + t.getMessage());
                            }
                        }
                    });
                } catch (Throwable ignored) {
                } finally {
                    speedBusy = false;
                }
            }
        }, "speed-check").start();
    }

    private void applySpeedPick(Clash c, String group, String cur, String best, double mbit) throws Exception {
        if (!running || c != clash || AppState.vpn != AppState.ON || AppState.switching || autoTag != null
                || !group.equals(activeGroup) || pinnedTag() != null || !cur.equals(c.now(group))) return;
        c.select(ConfigBuilder.SELECTOR, best);
        autoTag = best;
        recovery.answered();
        refreshStatus();
        Server s = byTag.get(best);
        AppState.banner("Выбран более быстрый сервер: " + (s != null ? s.name : best) + " · " + Speed.mbit(mbit), 1);
    }

    /** Drops the speed check's choice and hands traffic back to the group. */
    private void clearAuto(String group) throws Exception {
        if (autoTag == null) return;
        autoTag = null;
        clash.select(ConfigBuilder.SELECTOR, group);
    }

    /** The speed check's server stopped answering: back to the group's choice. */
    private void watchAuto(String group, String tag) throws Exception {
        int generation = probeGeneration;
        int d = checkedDelay(clash, tag, 5000);
        if (!running || generation != probeGeneration) return;
        if (d > 0) {
            recovery.answered();
            AppState.ping = d;
            AppState.changed();
            maybeLoadCheck(tag);
            return;
        }
        int deadCount = recovery.missed(tag);
        Server s = byTag.get(tag);
        AppState.log("Сервер " + (s != null ? s.name : tag) + " не ответил (" + deadCount + ")");
        if (deadCount < 2) return;
        recordQuality(tag, group, sampleKey(tag, group), false, 0, android.os.SystemClock.elapsedRealtime());
        recovery.answered();
        clearAuto(group);
        if (clash.groupCheck(group, 5000).isEmpty() && clash.testGroup(group, 4000).isEmpty()) {
            safeReevaluate("dead");
            return;
        }
        try {
            clash.closeAll();
        } catch (Exception ignored) {
        }
        refreshStatus();
        AppState.banner("Сервер перестал отвечать — переключено на " + AppState.serverName, 2);
    }

    private void watchPinned(String tag) throws Exception {
        int generation = probeGeneration;
        int d = checkedDelay(clash, tag, 5000);
        if (!running || generation != probeGeneration) return;
        if (d > 0) {
            recovery.answered();
            AppState.ping = d;
            Server selected = byTag.get(tag);
            if (selected != null && selected.inProfile(prefs.pinned())) maybeLoadCheck(tag);
            AppState.changed();
            return;
        }
        AppState.ping = -1;
        AppState.changed();
        int deadCount = recovery.missed(tag);
        if (deadCount < 2) return;
        String pin = prefs.pinned();
        Server current = byTag.get(tag);
        if (Recovery.scanProfile(deadCount) && current != null && current.inProfile(pin) && selectProfile(pin, tag)) {
            clash.closeAll();
            refreshStatus();
            return;
        }
        if (deadCount == 2) AppState.banner("Выбранный сервер не отвечает", 2);
    }

    /** Selects a server by name; false when there is no such server. */
    private boolean applyPin(String name) throws Exception {
        for (Server s : servers) {
            if (s.group != Server.EXCLUDED && s.name.equals(name)) {
                clash.select(ConfigBuilder.SELECTOR, s.tag);
                recovery.answered();
                AppState.log("Сервер выбран вручную: " + s.name);
                return true;
            }
        }
        return selectProfile(name, null);
    }

    // Always stay within the selected profile, even if none of its members answers.
    private boolean selectProfile(String pin, String failed) throws Exception {
        final Clash c = clash;
        final int generation = probeGeneration;
        List<String> tags = Speed.profileMembers(servers, pin);
        if (failed != null) {
            tags.remove(failed);
            tags.removeAll(frozenNow());
        }
        if (tags.isEmpty()) return false;
        final Map<String, Integer> delays = new ConcurrentHashMap<>();
        c.testTags(tags, 4000, new Clash.Listener() {
            @Override public void onResult(String tag, int delay) {
                delays.put(tag, delay);
            }
        });
        if (!running || clash != c || generation != probeGeneration || !pin.equals(prefs.pinned())) return failed == null;
        AppState.pings.putAll(delays);
        long now = android.os.SystemClock.elapsedRealtime();
        String best = null;
        for (String tag : tags) {
            Integer d = delays.get(tag);
            if (d == null || d <= 0) continue;
            if (best == null || (failed == null ? d < delays.get(best)
                    : recovery.prefer(tag, d, best, delays.get(best), now))) best = tag;
        }
        if (best == null && failed != null) return false;
        String tag = best != null ? best : tags.get(0);
        c.select(ConfigBuilder.SELECTOR, tag);
        if (failed != null) recovery.leftFailed(failed, android.os.SystemClock.elapsedRealtime());
        recovery.answered();
        AppState.log("Выбран сервер профиля: " + nameOf(tag));
        return true;
    }

    /** name = "" returns to automatic choice. Called from the servers screen. */
    public void pin(final String name) {
        if (!running || exec == null || exec.isShutdown() || clash == null) return;
        prefs.pinned(name);
        exec.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (AppState.vpn == AppState.OFF || AppState.vpn == AppState.CONNECTING) return;
                    AppState.switching = true;
                    autoTag = null;
                    AppState.changed();
                    if (name.isEmpty()) {
                        AppState.log("Возврат к автовыбору");
                        if (ensureWorkingGroup(desiredGroup(), false) != null) {
                            if (AppState.vpn == AppState.WAITING && setVpn(AppState.ON))
                                AppState.since = System.currentTimeMillis();
                            laterSpeedCheck();
                        } else {
                            clash.select(ConfigBuilder.SELECTOR, desiredGroup());
                            if (!setVpn(AppState.WAITING)) return;
                            AppState.phase = "Ни один сервер не отвечает. Повторим подключение автоматически";
                            retryLater();
                        }
                    } else if (!applyPin(name)) {
                        prefs.pinned("");
                    }
                    AppState.switching = false;
                    refreshStatus();
                } catch (Throwable t) {
                    AppState.switching = false;
                    AppState.log("Не удалось выбрать сервер: " + t.getMessage());
                    AppState.changed();
                }
            }
        });
    }

    /**
     * The "Переключить" button in the notification: the next working server of the group, by ping.
     * A server chosen by hand stays chosen by hand; otherwise it is kept like the speed check's choice,
     * and the watchdog returns to the group if it stops answering.
     */
    private void switchNext() {
        if (!running || exec == null || exec.isShutdown() || clash == null) return;
        exec.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (!running || AppState.vpn != AppState.ON || AppState.switching) return;
                    String pt = pinnedTag();
                    Server ps = pt == null ? null : byTag.get(pt);
                    String group = ps == null ? activeGroup
                            : ps.group == Server.LTE ? ConfigBuilder.GROUP_LTE : ConfigBuilder.GROUP_REGULAR;
                    String cur = pt != null ? pt : autoTag != null ? autoTag : clash.now(group);
                    final Map<String, Integer> d = clash.delays();
                    List<String> members = clash.members(group);
                    List<String> order = new ArrayList<>();
                    for (String t : members) if (d.containsKey(t) && d.get(t) > 0) order.add(t);
                    java.util.Collections.sort(order, new java.util.Comparator<String>() {
                        @Override public int compare(String a, String b) { return d.get(a) - d.get(b); }
                    });
                    if (order.size() < 2) order = members; // no fresh pings: the subscription's order
                    if (order.size() < 2) {
                        AppState.banner("Других серверов нет", 2);
                        return;
                    }
                    String next = order.get((order.indexOf(cur) + 1) % order.size());
                    if (next.equals(cur)) return;
                    Server s = byTag.get(next);
                    if (ps != null && s != null) {
                        prefs.pinned(s.name);
                        applyPin(s.name);
                    } else {
                        clash.select(ConfigBuilder.SELECTOR, next);
                        autoTag = next;
                        recovery.answered();
                    }
                    try {
                        clash.closeAll(); // open connections move to the new server right away
                    } catch (Exception ignored) {
                    }
                    refreshStatus();
                    AppState.banner("Переключено на " + AppState.serverName, 1);
                } catch (Throwable t) {
                    AppState.log("Не удалось переключить сервер: " + t.getMessage());
                }
            }
        });
    }

    /** Measures the server in use right now (the "Пинг" button). */
    public void pingCurrent() {
        if (!running || clash == null || AppState.pingingCurrent) return;
        AppState.pingingCurrent = true;
        AppState.changed();
        final Clash c = clash;
        final int generation = probeGeneration;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String tag = pinnedTag();
                    if (tag == null) tag = autoTag;
                    if (tag == null) tag = c.now(activeGroup);
                    int d = tag.isEmpty() ? -1 : checkedDelay(c, tag, 5000);
                    if (!running || generation != probeGeneration || clash != c) return;
                    AppState.ping = d > 0 ? d : -1;
                    if (!tag.isEmpty()) AppState.pings.put(tag, d > 0 ? d : -1);
                    AppState.log("Пинг текущего сервера: " + (d > 0 ? d + " мс" : "нет ответа"));
                } catch (Exception e) {
                    if (generation == probeGeneration && c == clash) AppState.ping = -1;
                } finally {
                    AppState.pingingCurrent = false;
                    AppState.changed();
                }
            }
        }, "ping-current").start();
    }

    /** Measures every server through itself (the VPN must be on). */
    public void pingAll() {
        if (!running || clash == null || AppState.pinging) return;
        AppState.pinging = true;
        AppState.changed();
        final Clash c = clash;
        final int generation = probeGeneration;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    List<String> tags = new ArrayList<>();
                    for (Server s : servers) if (s.group != Server.EXCLUDED) tags.add(s.tag);
                    if (generation != probeGeneration || c != clash) return;
                    AppState.pings.clear();
                    c.testTags(tags, 5000, new Clash.Listener() {
                        @Override public void onResult(String tag, int delay) {
                            if (generation != probeGeneration || c != clash) return;
                            AppState.pings.put(tag, delay);
                            AppState.changed();
                        }
                    });
                } finally {
                    AppState.pinging = false;
                    AppState.changed();
                }
            }
        }, "ping-all").start();
    }

    /* ---------- subscription auto-update ---------- */

    private synchronized void finishSubCheck() { subQueued = false; }

    /** Returns true while a worker owns the pending refresh. */
    private boolean checkSub() {
        if (!running) return false;
        SubReminder.check(this, prefs);
        if (System.currentTimeMillis() - prefs.subUpdated() < SUB_REFRESH_MS) return false;
        final List<String> urls = prefs.subUrls();
        boolean anyHttp = false;
        for (String u : urls) anyHttp |= Subs.isHttp(u);
        if (!anyHttp) return false;
        final boolean restricted = AppState.wl == AppState.WL_ON;
        final Clash core = AppState.vpn == AppState.ON ? clash : null;
        if (AppState.wl == AppState.WL_NONET || (restricted && core == null)) {
            subPending = true;
            return false;
        }
        subPending = false;
        final int generation = probeGeneration;
        final ScheduledExecutorService owner = exec;
        final List<String> routes = subscriptionRoutes(restricted, core);
        if (!running || generation != probeGeneration) {
            subPending = true;
            return false;
        }
        if (restricted) AppState.log("Белые списки — загрузка подписки через VPN");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final List<Subs.Entry> entries = loadSubs(urls, routes, core, generation);
                    owner.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                if (running && owner == exec && generation == probeGeneration
                                        && urls.equals(prefs.subUrls())) applySubscription(entries, urls);
                            } catch (Exception ignored) {
                                AppState.log("Не удалось применить подписки");
                            } finally {
                                if (owner == exec) finishSubCheck();
                            }
                        }
                    });
                } catch (Exception ignored) {
                    if (owner == exec) finishSubCheck();
                }
            }
        }, "sub-refresh").start();
        return true;
    }

    private void applySubscription(List<Subs.Entry> entries, List<String> urls) throws Exception {
        if (entries.size() != urls.size()) {
            AppState.log("Обновлены не все подписки, сохраняем текущие серверы");
            return;
        }
        List<String> warnings = new ArrayList<>();
        List<Server> fresh = Subs.arrange(Subs.merge(entries, warnings, new ArrayList<String>()), prefs);
        if (!hasUsableServer(fresh)) {
            AppState.log("Обновление подписки не дало доступных серверов, повтор позже");
            return;
        }
        markSubs(entries, urls.size());
        if (signature(fresh).equals(serversSig)) {
            AppState.log("Автообновление: подписки не изменились");
            return;
        }
        AppState.log("Автообновление: серверы в подписке изменились, перезапуск ядра");
        if (!running) return;
        try {
            restartCore(fresh, warnings);
        } catch (Exception e) {
            AppState.log("Перезапуск ядра не удался: " + e);
            fail("Не удалось применить обновлённую подписку: " + e.getMessage());
            return;
        }
        AppState.banner("Подписка обновлена · " + AppState.lastServers.replace("Серверов: ", "серверов: "), 1);
    }

    /** Restarts only the core with new servers; the VPN interface and the notification stay. */
    private void restartCore(List<Server> fresh, List<String> warnings) throws Exception {
        restartCore(fresh, warnings, "Применение обновлённой подписки");
    }

    private void restartCore(List<Server> fresh, List<String> warnings, String phase) throws Exception {
        if (!setVpn(AppState.CONNECTING)) return;
        coreUp = false;
        AppState.phase = phase;
        AppState.changed();
        if (periodic != null) periodic.cancel(false);
        if (statusTask != null) statusTask.cancel(false);
        if (watchdog != null) watchdog.cancel(false);
        if (pendingReeval != null) pendingReeval.cancel(false);
        stopHelper();
        applyServers(fresh, warnings);
        startCore();
    }

    /** Stops the core process and waits for it, without treating that as a crash. */
    private void stopHelper() {
        stopXray();
        Process p = helper;
        helper = null;
        OutputStream in = helperIn;
        helperIn = null;
        if (p == null) return;
        try {
            if (in != null) {
                in.write("stop\n".getBytes());
                in.flush();
            }
        } catch (Exception ignored) {
        }
        try {
            if (!p.waitFor(4, TimeUnit.SECONDS)) p.destroy();
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    /* ---------- group logic ---------- */

    private String desiredGroup() {
        boolean wantLte;
        if (Prefs.MODE_NET.equals(prefs.mode())) wantLte = "cell".equals(AppState.net);
        else wantLte = AppState.wl == AppState.WL_ON;
        if (wantLte && hasLte) return ConfigBuilder.GROUP_LTE;
        if (!wantLte && hasRegular) return ConfigBuilder.GROUP_REGULAR;
        return hasRegular ? ConfigBuilder.GROUP_REGULAR : ConfigBuilder.GROUP_LTE;
    }

    private static String groupLabel(String g) {
        return ConfigBuilder.GROUP_LTE.equals(g) ? "LTE" : "обычные";
    }

    private String other(String g) {
        if (ConfigBuilder.GROUP_LTE.equals(g)) return hasRegular ? ConfigBuilder.GROUP_REGULAR : null;
        return hasLte ? ConfigBuilder.GROUP_LTE : null;
    }

    /** Tests the group, falls back to the other group. Returns the group in use or null. */
    private String ensureWorkingGroup(String group, boolean initial) throws Exception {
        int generation = probeGeneration;
        if (initial && fastStart(group)) return group;
        Map<String, Integer> res = initial ? quickTest(group) : clash.testGroup(group, 5000);
        AppState.log("Пинг (" + groupLabel(group) + "): отвечают " + res.size() + " из " + countGroup(group));
        String use = group;
        // Limit extra probes to the current member, even for large subscriptions.
        if (res.isEmpty() && running && generation == probeGeneration) {
            String tag = clash.now(group);
            int delay = fallbackDelay(clash, tag, generation);
            if (delay > 0) res = java.util.Collections.singletonMap(tag, delay);
        }
        if (res.isEmpty()) {
            String alt = other(group);
            if (alt != null) {
                Map<String, Integer> r2 = clash.testGroup(alt, 5000);
                AppState.log("Пинг (" + groupLabel(alt) + "): отвечают " + r2.size() + " из " + countGroup(alt));
                if (!r2.isEmpty()) {
                    use = alt;
                    res = r2;
                    boolean blockedNow = ConfigBuilder.GROUP_REGULAR.equals(group);
                    if (!initial && (!blockedNow || blockedNow != AppState.regularBlocked)) {
                        AppState.banner(groupLabel(group) + " не отвечают — переключено на " + groupLabel(alt), 2);
                    }
                }
            }
        }
        if (res.isEmpty() || generation != probeGeneration || !running) return null;
        AppState.regularBlocked = ConfigBuilder.GROUP_LTE.equals(use) && ConfigBuilder.GROUP_REGULAR.equals(group);
        if (AppState.regularBlocked) AppState.log("Обычные серверы не отвечают, хотя белых списков нет — используются серверы для БС");
        clash.select(ConfigBuilder.SELECTOR, use);
        autoTag = null;
        activeGroup = use;
        AppState.group = use;
        AppState.alive = res.size();
        AppState.groupSize = countGroup(use);
        return use;
    }

    /** Waits at most QUICK_GRACE_MS after the first answer; the full count comes later. */
    private Map<String, Integer> quickTest(final String group) throws Exception {
        final int generation = probeGeneration;
        return clash.testGroup(group, 5000, QUICK_GRACE_MS, new Clash.Done() {
            @Override public void onDone(Map<String, Integer> all) {
                if (!running || generation != probeGeneration || !group.equals(activeGroup)) return;
                AppState.log("Пинг (" + groupLabel(group) + ") полностью: отвечают " + all.size() + " из " + countGroup(group));
                AppState.alive = all.size();
                AppState.changed();
                final Map<String, Integer> res = all;
                try {
                    exec.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                if (generation == probeGeneration) preferFaster(group, res);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static final long QUICK_GRACE_MS = 1500;

    private int countGroup(String g) {
        int want = ConfigBuilder.GROUP_LTE.equals(g) ? Server.LTE : Server.REGULAR;
        int n = 0;
        for (Server s : servers) if (s.group == want || want == Server.LTE && s.both && s.group == Server.REGULAR) n++;
        return n;
    }

    private synchronized void retryLater() {
        if (AppState.vpn != AppState.WAITING) return;
        // Never postpone a network callback that is already queued.
        if (pendingReeval != null && !pendingReeval.isDone()) return;
        scheduleReevaluate("retry", recovery.nextDelay(android.os.SystemClock.elapsedRealtime()));
    }

    private synchronized void scheduleReevaluate(final String cause, long delayMs) {
        if (!running || exec == null || exec.isShutdown()) return;
        if (pendingReeval != null) pendingReeval.cancel(false);
        try {
            final int generation = probeGeneration;
            pendingRetry = "retry".equals(cause);
            pendingReeval = exec.schedule(new Runnable() {
                @Override public void run() {
                    synchronized (BoxVpnService.this) {
                        if (generation != probeGeneration || !running) return;
                        pendingReeval = null;
                        pendingRetry = false;
                    }
                    if (!"retry".equals(cause) || AppState.vpn == AppState.WAITING) safeReevaluate(cause);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void safeReevaluate(String cause) {
        try {
            reevaluate(cause);
        } catch (Throwable t) {
            AppState.log("Ошибка проверки: " + t.getMessage());
            AppState.switching = false;
            AppState.changed();
            if (AppState.vpn == AppState.WAITING) retryLater();
        }
    }

    private void reevaluate(String cause) throws Exception {
        if (!running || clash == null) return;
        int generation = probeGeneration;
        synchronized (this) {
            if ("periodic".equals(cause) && AppState.vpn == AppState.WAITING
                    && pendingReeval != null && !pendingReeval.isDone()) return;
        }
        int prevWl = AppState.wl;
        boolean periodicCheck = "periodic".equals(cause) || "confirm".equals(cause);
        if (!probeWl(periodicCheck && AppState.vpn == AppState.ON)) return;
        if (!running || generation != probeGeneration) return;
        if (subPending && (AppState.wl == AppState.WL_OFF || AppState.vpn == AppState.ON)) queueSubCheck();
        if (AppState.wl == AppState.WL_NONET) {
            if (AppState.vpn != AppState.WAITING) {
                if (!setVpn(AppState.WAITING)) return;
                AppState.phase = "Нет интернета. Подключение после появления сети";
                AppState.log("Сеть пропала — ожидание");
                AppState.changed();
            }
            retryLater();
            return;
        }
        String manual = pinnedTag();
        if (manual != null) {
            if (AppState.vpn == AppState.WAITING) {
                int delay = checkedDelay(clash, manual, 3000);
                if (generation != probeGeneration || !running) return;
                if (delay <= 0) {
                    String pin = prefs.pinned();
                    Server chosen = byTag.get(manual);
                    if (chosen == null || !chosen.inProfile(pin) || !selectProfile(pin, manual)) {
                        AppState.phase = "Выбранный сервер не отвечает. Повторная проверка";
                        AppState.changed();
                        retryLater();
                        return;
                    }
                }
                if (!setVpn(AppState.ON)) return;
                AppState.since = System.currentTimeMillis();
            }
            refreshStatus();
            return;
        }
        String want = desiredGroup();
        String prevServer = AppState.serverName;
        boolean wasWaiting = AppState.vpn == AppState.WAITING;
        if (periodicCheck && !wasWaiting && ConfigBuilder.GROUP_LTE.equals(activeGroup)
                && ConfigBuilder.GROUP_REGULAR.equals(want)) {
            checkRegularReturn(generation);
            return;
        }
        AppState.switching = true;
        AppState.changed();

        String used;
        if (autoTag != null) {
            if (periodicCheck && want.equals(activeGroup) && !wasWaiting) {
                AppState.switching = false;
                refreshStatus(); // the watchdog looks after the speed check's server
                return;
            }
            if ("net".equals(cause) && want.equals(activeGroup)) {
                String current = autoTag;
                int delay = checkedDelay(clash, current, 2500);
                if (!running || generation != probeGeneration) {
                    AppState.switching = false;
                    return;
                }
                if (delay > 0 && current.equals(autoTag)) {
                    AppState.switching = false;
                    if (wasWaiting && setVpn(AppState.ON)) AppState.since = System.currentTimeMillis();
                    refreshStatus();
                    maybeLoadCheck(current);
                    return;
                }
            }
            clearAuto(activeGroup);
        }
        if (!want.equals(activeGroup) || wasWaiting) {
            used = ensureWorkingGroup(want, false);
        } else {
            // same group: urltest keeps it fresh; test now only after a network change or a failure
            String cur = clash.now(activeGroup);
            int d = cur.isEmpty() ? -1 : clash.lastDelay(cur);
            if (d > 0 && !"net".equals(cause) && !"dead".equals(cause)) {
                used = activeGroup;
            } else {
                Map<String, Integer> res = clash.testGroup(activeGroup, 5000);
                AppState.alive = res.size();
                if (res.isEmpty()) used = ensureWorkingGroup(activeGroup, false);
                else used = activeGroup;
            }
        }
        AppState.switching = false;
        if (generation != probeGeneration || !running) return;
        if (used == null) {
            if (!setVpn(AppState.WAITING)) return;
            AppState.phase = "Ни один сервер не отвечает. Повторим подключение автоматически";
            AppState.changed();
            retryLater();
            return;
        }
        if (wasWaiting) {
            if (!setVpn(AppState.ON)) return;
            AppState.since = System.currentTimeMillis();
            String pn = prefs.pinned();
            if (!pn.isEmpty() && !applyPin(pn)) prefs.pinned("");
        }
        refreshStatus();
        String name = AppState.serverName;
        if (!name.equals(prevServer) && !prevServer.isEmpty()) {
            String msg;
            if ("wl".equals(cause) || prevWl != AppState.wl) {
                msg = (AppState.wl == AppState.WL_ON ? "Включились белые списки" : "Белые списки выключились") + " — переключено на " + name;
                AppState.banner(msg, AppState.wl == AppState.WL_ON ? 2 : 1);
            } else if ("net".equals(cause)) {
                AppState.banner(netName() + " — переключено на " + name, 2);
            } else {
                AppState.log("Сервер сменился: " + prevServer + " → " + name);
            }
        }
        AppState.changed();
        if (!"periodic".equals(cause)) laterSpeedCheck();
    }

    private void refreshStatus() throws Exception {
        if (clash == null) return;
        String group = clash.now(ConfigBuilder.SELECTOR);
        if (group.isEmpty()) return;
        String tag;
        Server picked = byTag.get(group);
        if (picked != null) {
            tag = group;
            group = picked.group == Server.LTE ? ConfigBuilder.GROUP_LTE : ConfigBuilder.GROUP_REGULAR;
            AppState.pinned = tag.equals(autoTag) ? "" : picked.name;
        } else {
            tag = clash.now(group);
            AppState.pinned = "";
        }
        recovery.observe(tag, android.os.SystemClock.elapsedRealtime());
        Server s = byTag.get(tag);
        AppState.group = group;
        AppState.serverName = s != null ? s.name : tag;
        AppState.ping = tag.isEmpty() ? -1 : clash.lastDelay(tag);
        AppState.groupSize = countGroup(group);
        updateNotification();
        AppState.changed();
    }

    // Keep serving traffic through LTE while testing a regular outbound in isolation.
    private void checkRegularReturn(final int generation) {
        if (loadBusy || speedBusy || !prefs.pinned().isEmpty()
                || !recovery.canOptimize(android.os.SystemClock.elapsedRealtime())) return;
        final Clash c = clash;
        final String group = ConfigBuilder.GROUP_REGULAR;
        loadBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Map<String, Integer> delays = c.testGroup(group, 3500);
                    String tag = WlDecision.candidate(delays, frozenNow(), failedRegular);
                    if (tag == null || !canReturn(c, generation)) {
                        loadBusy = false;
                        return;
                    }
                    boolean loaded = Speed.loads(ConfigBuilder.SPEED_PORT, tag, c.secret());
                    exec.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                if (pinnedTag() != null || !canReturn(c, generation)) return;
                                long now = android.os.SystemClock.elapsedRealtime();
                                recordQuality(tag, group, sampleKey(tag, group), loaded, delays.get(tag), now);
                                if (!loaded) {
                                    if (!failedRegular.add(tag)) {
                                        failedRegular.clear();
                                        failedRegular.add(tag);
                                    }
                                    AppState.log("Обычный сервер не прошёл загрузку, остаёмся на БС");
                                    return;
                                }
                                c.select(ConfigBuilder.SELECTOR, tag);
                                autoTag = tag;
                                activeGroup = group;
                                failedRegular.clear();
                                lastLoadTag = tag;
                                lastLoad = now;
                                loadFails = 0;
                                recovery.answered();
                                AppState.regularBlocked = false;
                                AppState.alive = delays.size();
                                refreshStatus();
                                AppState.banner("Снова доступны обычные серверы — " + nameOf(tag), 1);
                            } catch (Exception e) {
                                AppState.log("Возврат на обычные серверы: " + e.getMessage());
                            } finally {
                                loadBusy = false;
                            }
                        }
                    });
                } catch (Exception e) {
                    loadBusy = false;
                    if (running) AppState.log("Проверка обычных серверов: " + e.getMessage());
                }
            }
        }, "regular-return").start();
    }

    private boolean canReturn(Clash c, int generation) {
        return running && clash == c && generation == probeGeneration && AppState.vpn == AppState.ON
                && pendingWl == WlDecision.UNKNOWN && recovery.canOptimize(android.os.SystemClock.elapsedRealtime())
                && !AppState.switching && ConfigBuilder.GROUP_LTE.equals(activeGroup)
                && ConfigBuilder.GROUP_REGULAR.equals(desiredGroup()) && prefs.pinned().isEmpty();
    }

    private boolean probeWl(boolean ongoing) {
        int generation = probeGeneration;
        Network physical = underlying;
        if (physical == null) {
            AppState.wl = AppState.WL_NONET;
            AppState.wlSkipped = AppState.wlChecking = false;
            AppState.wlDetail = "Нет сети";
            AppState.changed();
            return true;
        }
        if ("wifi".equals(AppState.net)) {
            // operators' white lists exist only on mobile networks: no probing on Wi-Fi
            boolean was = AppState.wlSkipped;
            AppState.wl = AppState.WL_OFF;
            AppState.wlSkipped = true;
            AppState.wlChecking = false;
            AppState.wlDetail = "На Wi-Fi не проверяются";
            if (!was) AppState.log("Wi-Fi: белые списки не проверяются");
            AppState.changed();
            return true;
        }
        AppState.wlSkipped = false;
        AppState.wlChecking = true;
        AppState.changed();
        WlProbe.Result r = WlProbe.run(physical);
        if (!running || generation != probeGeneration || !physical.equals(underlying)) return false;
        int next = ongoing ? WlDecision.ongoing(AppState.wl, r.state, r.foreignOk()) : r.state;
        if (ongoing && WlDecision.confirm(AppState.wl, next, pendingWl)) {
            pendingWl = next;
            AppState.wlChecking = false;
            AppState.wlDetail = "Повторная проверка через 12 секунд";
            AppState.log("Изменение доступности сайтов — повторная проверка через 12 секунд");
            AppState.changed();
            scheduleReevaluate("confirm", 12000);
            return false;
        }
        pendingWl = WlDecision.UNKNOWN;
        AppState.wl = next;
        AppState.wlDetail = r.detail();
        AppState.wlChecking = false;
        AppState.log(next == r.state ? r.logLine() : "БС: ответил только один зарубежный сайт, сохраняем режим");
        AppState.changed();
        return true;
    }

    /* ---------- core process ---------- */

    private static final int CRASH_KEEP = 60;

    private static boolean isCrashStart(String l) {
        return l.startsWith("panic: ") || l.startsWith("fatal error: ") || l.startsWith("runtime: ")
                || l.startsWith("SIG") || l.startsWith("unexpected fault");
    }

    private void startHelper(File cfg) throws Exception {
        String bin = getApplicationInfo().nativeLibraryDir + "/libsbhelper.so";
        File work = new File(getFilesDir(), "core");
        work.mkdirs();
        ProcessBuilder pb = new ProcessBuilder(bin, sockPath, cfg.getAbsolutePath(), work.getAbsolutePath());
        pb.redirectErrorStream(true);
        pb.directory(work);
        final Process proc = pb.start();
        helper = proc;
        helperIn = proc.getOutputStream();
        lastIfaceLine = "";
        final InputStream out = proc.getInputStream();
        new Thread(new Runnable() {
            @Override public void run() {
                int skipped = 0;
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(out, "UTF-8"));
                    String line;
                    // A Go crash dumps every goroutine (thousands of lines) and would push its own
                    // first lines, the actual cause, out of the 400-line journal. Keep only the head.
                    int crashLines = -1;
                    while ((line = r.readLine()) != null) {
                        String l = stripAnsi(line);
                        if (crashLines < 0 && isCrashStart(l)) crashLines = 0;
                        if (crashLines >= 0) {
                            if (crashLines++ < CRASH_KEEP) AppState.log(l);
                            else skipped++;
                            continue;
                        }
                        // keep URL-test results and problems, drop per-connection noise
                        if (l.startsWith("DEBUG") && !l.contains("unavailable") && !l.contains("available:")) continue;
                        if (l.contains("dns: exchanged") || l.contains("inbound connection") || l.contains("outbound connection")
                                || l.contains("inbound packet connection") || l.contains("outbound packet connection")) continue;
                        AppState.log(l);
                    }
                } catch (Exception ignored) {
                }
                if (skipped > 0) AppState.log("… ещё " + skipped + " строк отчёта о сбое скрыто");
                if (running && !stopping && helper == proc) coreDied();
            }
        }, "core-log").start();
        pushIface();
    }

    /** The core is up and serving: its death from here on is a crash to recover from, not a failed start. */
    private volatile boolean coreUp;
    private final java.util.ArrayDeque<Long> crashes = new java.util.ArrayDeque<>();
    private static final int CRASH_RETRIES = 3;
    private static final long CRASH_WINDOW_MS = 10 * 60 * 1000L;

    /**
     * The core process died on its own. A working core is started again on the same VPN interface
     * (traffic waits, nothing leaks past the VPN); a core that keeps dying or never started stops the VPN.
     */
    private void coreDied() {
        boolean retry;
        synchronized (crashes) {
            long now = android.os.SystemClock.elapsedRealtime();
            while (!crashes.isEmpty() && now - crashes.peekFirst() > CRASH_WINDOW_MS) crashes.pollFirst();
            retry = coreUp && crashes.size() < CRASH_RETRIES;
            if (retry) crashes.addLast(now);
        }
        if (!retry) {
            AppState.log("Ядро остановилось");
            fail("Ядро остановилось, подробности в журнале");
            return;
        }
        coreUp = false;
        AppState.log("Ядро остановилось — перезапуск");
        try {
            exec.execute(new Runnable() {
                @Override public void run() {
                    if (!running) return;
                    try {
                        restartCore(new ArrayList<Server>(servers), new ArrayList<String>(), "Перезапуск ядра");
                    } catch (Throwable t) {
                        AppState.log("Перезапуск ядра: " + t);
                        fail("Ядро остановилось, подробности в журнале");
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            // the VPN is being turned off
        }
    }

    /* ---------- bundled Xray for transports sing-box lacks (xhttp) ---------- */

    /** Gives every Xray-carried server a local port and fresh credentials; builds the Xray config. */
    private void prepareXray() {
        xrayConfig = null;
        int n = 0;
        for (Server s : servers) if (s.xray != null && s.group != Server.EXCLUDED) n++;
        if (n == 0) return;
        String user = randomHex(6), pass = randomHex(12);
        int port = 20000 + new SecureRandom().nextInt(20000);
        List<Server> used = new ArrayList<>();
        for (Server s : servers) {
            if (s.xray == null || s.group == Server.EXCLUDED) continue;
            s.outbound.put("server_port", port++);
            s.outbound.put("username", user);
            s.outbound.put("password", pass);
            used.add(s);
        }
        xrayConfig = XrayJson.buildCoreConfig(used, user, pass);
        AppState.log("xhttp-серверов: " + n + ", они пойдут через ядро Xray");
    }

    private void startXray() {
        if (xrayConfig == null) return;
        try {
            File work = new File(getFilesDir(), "xray");
            work.mkdirs();
            File cfg = new File(work, "config.json");
            FileOutputStream fo = new FileOutputStream(cfg);
            fo.write(xrayConfig.getBytes("UTF-8"));
            fo.close();
            String bin = getApplicationInfo().nativeLibraryDir + "/libxray.so";
            ProcessBuilder pb = new ProcessBuilder(bin, "run", "-c", cfg.getAbsolutePath());
            pb.environment().put("XRAY_LOCATION_ASSET", work.getAbsolutePath());
            pb.redirectErrorStream(true);
            pb.directory(work);
            final Process proc = pb.start();
            xrayProc = proc;
            final InputStream out = proc.getInputStream();
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        BufferedReader r = new BufferedReader(new InputStreamReader(out, "UTF-8"));
                        String line;
                        while ((line = r.readLine()) != null) {
                            String l = stripAnsi(line).trim();
                            if (l.isEmpty() || l.contains("[Info]") || l.contains("[Debug]") || l.contains(" accepted ")) continue;
                            AppState.log("Xray: " + l);
                        }
                    } catch (Exception ignored) {
                    }
                    if (running && !stopping && xrayProc == proc) {
                        AppState.log("Ядро Xray остановилось — xhttp-серверы недоступны, остальные работают");
                    }
                }
            }, "xray-log").start();
        } catch (Exception e) {
            AppState.log("Не удалось запустить Xray: " + e.getMessage() + " — xhttp-серверы недоступны");
        }
    }

    private void stopXray() {
        final Process p = xrayProc;
        xrayProc = null;
        if (p == null) return;
        p.destroy();
        try {
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    private static String stripAnsi(String s) {
        return s.replaceAll("\u001B\\[[;\\d]*m", "");
    }

    private synchronized void pushIface() {
        if (helperIn == null) return;
        String line;
        Network n = underlying;
        LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
        if (lp == null || lp.getInterfaceName() == null) {
            line = "noiface\n";
        } else {
            int idx = ifIndex(lp.getInterfaceName());
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            boolean metered = nc != null && !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            line = "iface " + lp.getInterfaceName() + " " + idx + " " + (metered ? 1 : 0) + "\n";
        }
        if (line.equals(lastIfaceLine)) return;
        lastIfaceLine = line;
        try {
            helperIn.write(line.getBytes("UTF-8"));
            helperIn.flush();
        } catch (Exception e) {
            AppState.log("Не удалось передать сеть ядру: " + e.getMessage());
        }
    }

    private static int ifIndex(String name) {
        try {
            NetworkInterface ni = NetworkInterface.getByName(name);
            return ni == null ? -1 : ni.getIndex();
        } catch (Exception e) {
            return -1;
        }
    }

    /* ---------- socket for the core ---------- */

    private void startServer() throws Exception {
        File f = new File(getFilesDir(), "core.sock");
        f.delete();
        sockPath = f.getAbsolutePath();
        bindSocket = new LocalSocket();
        bindSocket.bind(new LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM));
        server = new LocalServerSocket(bindSocket.getFileDescriptor());
        new Thread(new Runnable() {
            @Override public void run() {
                while (running) {
                    try {
                        final LocalSocket c = server.accept();
                        new Thread(new Runnable() {
                            @Override public void run() { handle(c); }
                        }).start();
                    } catch (Exception e) {
                        if (running) AppState.log("Сокет ядра: " + e.getMessage());
                        break;
                    }
                }
            }
        }, "core-sock").start();
    }

    private void closeServer() {
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        try {
            if (bindSocket != null) bindSocket.close();
        } catch (Exception ignored) {
        }
        server = null;
        bindSocket = null;
    }

    private void handle(LocalSocket c) {
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String line = r.readLine();
            if (line == null) return;
            JSONObject req = new JSONObject(line);
            String m = req.optString("m");
            OutputStream os = c.getOutputStream();
            if ("openTun".equals(m)) {
                ParcelFileDescriptor pfd = openTun(req);
                if (pfd == null) {
                    os.write("{\"error\":\"VPN не разрешён\"}\n".getBytes("UTF-8"));
                } else {
                    c.setFileDescriptorsForSend(new FileDescriptor[]{pfd.getFileDescriptor()});
                    os.write("{\"ok\":true}\n".getBytes("UTF-8"));
                }
            } else if ("interfaces".equals(m)) {
                os.write((interfaces().toString() + "\n").getBytes("UTF-8"));
            } else {
                os.write("{\"error\":\"unknown\"}\n".getBytes("UTF-8"));
            }
            os.flush();
        } catch (Exception e) {
            AppState.log("Запрос ядра: " + e.getMessage());
        } finally {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    private synchronized ParcelFileDescriptor openTun(JSONObject req) throws Exception {
        if (tunPfd != null) return tunPfd;
        Builder b = new Builder();
        b.setSession(getString(R.string.app_name));
        int mtu = req.optInt("mtu", 9000);
        b.setMtu(mtu > 0 ? mtu : 9000);
        boolean v6 = false;
        JSONArray a4 = req.optJSONArray("inet4");
        JSONArray a6 = req.optJSONArray("inet6");
        if (a4 != null) for (int i = 0; i < a4.length(); i++) addAddr(b, a4.getString(i));
        else b.addAddress("172.19.0.1", 30);
        if (a6 != null && a6.length() > 0) {
            for (int i = 0; i < a6.length(); i++) addAddr(b, a6.getString(i));
            v6 = true;
        }
        String dns = req.optString("dns", "");
        b.addDnsServer(dns.isEmpty() ? "172.19.0.2" : dns);
        JSONArray r4 = req.optJSONArray("routes4");
        if (r4 != null && r4.length() > 0) for (int i = 0; i < r4.length(); i++) addRoute(b, r4.getString(i));
        else b.addRoute("0.0.0.0", 0);
        if (v6) {
            JSONArray r6 = req.optJSONArray("routes6");
            if (r6 != null && r6.length() > 0) for (int i = 0; i < r6.length(); i++) addRoute(b, r6.getString(i));
            else b.addRoute("::", 0);
        }
        b.addDisallowedApplication(getPackageName());
        int skipped = 0;
        Set<String> locked = prefs.lockedApps();
        for (String pkg : prefs.excludedApps()) {
            if (pkg.equals(getPackageName()) || locked.contains(pkg)) continue;
            try {
                b.addDisallowedApplication(pkg);
                skipped++;
            } catch (Exception ignored) {
                // app was uninstalled
            }
        }
        if (skipped > 0) AppState.log("Приложений без VPN: " + skipped);
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false);
        Intent open = new Intent(this, MainActivity.class);
        b.setConfigureIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        tunPfd = b.establish();
        if (tunPfd == null) AppState.log("Система не дала создать VPN-интерфейс");
        else {
            AppState.log("VPN-интерфейс создан");
            unlock(); // the tunnel replaced it
        }
        return tunPfd;
    }

    private static void addAddr(Builder b, String cidr) {
        int s = cidr.indexOf('/');
        b.addAddress(cidr.substring(0, s), Integer.parseInt(cidr.substring(s + 1)));
    }

    private static void addRoute(Builder b, String cidr) {
        int s = cidr.indexOf('/');
        b.addRoute(cidr.substring(0, s), Integer.parseInt(cidr.substring(s + 1)));
    }

    private JSONObject interfaces() throws Exception {
        JSONArray list = new JSONArray();
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (nc == null || lp == null || lp.getInterfaceName() == null) continue;
            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            String name = lp.getInterfaceName();
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("index", ifIndex(name));
            int mtu = 0;
            if (Build.VERSION.SDK_INT >= 29) mtu = lp.getMtu();
            if (mtu <= 0) {
                try {
                    NetworkInterface ni = NetworkInterface.getByName(name);
                    if (ni != null) mtu = ni.getMTU();
                } catch (Exception ignored) {
                }
            }
            o.put("mtu", mtu > 0 ? mtu : 1500);
            JSONArray addrs = new JSONArray();
            for (LinkAddress la : lp.getLinkAddresses()) {
                addrs.put(la.getAddress().getHostAddress().replaceAll("%.*$", "") + "/" + la.getPrefixLength());
            }
            o.put("addrs", addrs);
            JSONArray dnsArr = new JSONArray();
            for (InetAddress d : lp.getDnsServers()) dnsArr.put(d.getHostAddress());
            o.put("dns", dnsArr);
            int type = 3;
            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) type = 0;
            else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) type = 1;
            else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) type = 2;
            o.put("type", type);
            o.put("metered", !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
            o.put("flags", 0x1 | 0x40 | 0x1000);
            list.put(o);
        }
        return new JSONObject().put("list", list);
    }

    /* ---------- network tracking ---------- */

    private void registerNetwork() {
        defaultCb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { defaultNet = network; onNetworkChanged(); }
            @Override public void onLost(Network network) { if (network.equals(defaultNet)) defaultNet = null; onNetworkChanged(); }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) { onNetworkChanged(); }
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties lp) { onNetworkChanged(); }
        };
        allCb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { onNetworkChanged(); }
            @Override public void onLost(Network network) { onNetworkChanged(); }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                if (network.equals(underlying) && validated != nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    onNetworkChanged();
            }
        };
        try {
            cm.registerDefaultNetworkCallback(defaultCb);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(req, allCb);
        } catch (Exception e) {
            AppState.log("Не удалось следить за сетью: " + e.getMessage());
        }
        computeUnderlying();
    }

    private void unregisterNetwork() {
        try {
            if (defaultCb != null) cm.unregisterNetworkCallback(defaultCb);
        } catch (Exception ignored) {
        }
        try {
            if (allCb != null) cm.unregisterNetworkCallback(allCb);
        } catch (Exception ignored) {
        }
        defaultCb = null;
        allCb = null;
    }

    private synchronized void resetProbes() {
        probeGeneration++;
        pendingWl = WlDecision.UNKNOWN;
        failedRegular.clear();
        recovery.reset();
        AppState.pings.clear();
        AppState.wlChecking = false;
        lastFasterCheck = 0;
        if (pendingReeval != null) pendingReeval.cancel(false);
        pendingReeval = null;
        pendingRetry = false;
        frozen.clear();
        loadFails = 0;
        lastLoad = 0;
        lastLoadTag = "";
    }

    private synchronized void onNetworkChanged() {
        boolean wasValidated = validated;
        if (!running) return;
        String before = AppState.net;
        Network beforeNet = underlying;
        computeUnderlying();
        pushIface();
        boolean changed = (!wasValidated && validated && AppState.vpn == AppState.WAITING)
                || !AppState.net.equals(before) || (underlying == null) != (beforeNet == null)
                || (underlying != null && !underlying.equals(beforeNet));
        if (changed) {
            resetProbes();
            AppState.log("Сеть: " + netName());
            AppState.changed();
            if (AppState.vpn == AppState.ON || AppState.vpn == AppState.WAITING) scheduleReevaluate("net", 1500);
        }
    }

    /** The physical network the core should use: the default one, or any non-VPN network with internet. */
    private void computeUnderlying() {
        Network pick = null;
        Network d = defaultNet;
        if (d != null) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(d);
            if (nc != null && !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) pick = d;
        }
        if (pick == null) {
            Network cell = null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { pick = n; break; }
                if (cell == null) cell = n;
            }
            if (pick == null) pick = cell;
        }
        underlying = pick;
        validated = false;
        String net = "none";
        if (pick != null) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(pick);
            if (nc != null) {
                validated = nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) net = "wifi";
                else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) net = "cell";
                else net = "other";
            }
        }
        AppState.net = net;
    }

    private static String netName() {
        switch (AppState.net) {
            case "wifi": return "Wi-Fi";
            case "cell": return "Мобильная сеть";
            case "other": return "Сеть";
            default: return "Нет сети";
        }
    }

    /* ---------- diagnostics ---------- */

    private int checkedDelay(Clash c, String tag, int timeout) throws Exception {
        int generation = probeGeneration;
        int delay;
        try {
            delay = c.proxyDelay(tag, ConfigBuilder.TEST_URL, timeout);
        } catch (java.net.SocketTimeoutException timeoutError) {
            delay = -1;
        }
        return delay > 0 ? delay : fallbackDelay(c, tag, generation);
    }

    private int fallbackDelay(final Clash c, final String tag, int generation) throws Exception {
        if (tag.isEmpty() || !running || c != clash || generation != probeGeneration) return -1;
        if (!c.alive()) {
            if (running && generation == probeGeneration && c == clash)
                AppState.log("Диагностика VPN. Локальное ядро не отвечает");
            return -1;
        }
        Diagnosis.Link link = underlying == null ? Diagnosis.Link.OFFLINE
                : validated ? Diagnosis.Link.ONLINE : Diagnosis.Link.UNKNOWN;
        Diagnosis result = Diagnosis.investigate(new Diagnosis.Probe() {
            @Override public int delay(String url) throws Exception {
                try {
                    return c.proxyDelay(tag, url, 1800, 2300);
                } catch (java.net.SocketTimeoutException timeoutError) {
                    return -1;
                }
            }
        }, link);
        if (!running || c != clash || generation != probeGeneration) return -1;
        AppState.log("Диагностика VPN. " + result.message);
        return result.delay;
    }

    private String directCheck(String url) {
        try {
            int d = clash.proxyDelay("direct", url, 5000);
            return d > 0 ? "ok " + d + " мс" : "нет ответа";
        } catch (Exception e) {
            return "ошибка (" + e.getMessage() + ")";
        }
    }

    /** One line per server without keys: protocol, transport, security, SNI, flow. */
    @SuppressWarnings("unchecked")
    private static String describe(Server s) {
        Map<String, Object> o = s.outbound;
        StringBuilder sb = new StringBuilder();
        sb.append(s.tag).append(" [").append(s.groupLabel()).append("] ").append(s.name).append(": ");
        sb.append(o.get("type"));
        Object tr = o.get("transport");
        sb.append(' ').append(tr instanceof Map ? ((Map<String, Object>) tr).get("type") : "tcp");
        Object tls = o.get("tls");
        if (tls instanceof Map) {
            Map<String, Object> t = (Map<String, Object>) tls;
            sb.append(t.containsKey("reality") ? " reality" : " tls");
            if (t.get("server_name") != null) sb.append(" sni=").append(t.get("server_name"));
            Object utls = t.get("utls");
            if (utls instanceof Map) sb.append(" fp=").append(((Map<String, Object>) utls).get("fingerprint"));
        } else {
            sb.append(" без tls");
        }
        if (o.get("flow") != null) sb.append(" flow=").append(o.get("flow"));
        sb.append(" порт ").append(o.get("server_port"));
        return sb.toString();
    }

    /* ---------- misc ---------- */

    private void copyRules(File dir) throws Exception {
        dir.mkdirs();
        String[] names = getAssets().list("rules");
        if (names == null) return;
        long stamp = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
        File marker = new File(dir, ".stamp");
        if (marker.exists() && marker.lastModified() == stamp) return;
        for (String n : names) {
            InputStream in = getAssets().open("rules/" + n);
            FileOutputStream out = new FileOutputStream(new File(dir, n));
            byte[] buf = new byte[65536];
            int k;
            while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
            in.close();
            out.close();
        }
        new FileOutputStream(marker).close();
        marker.setLastModified(stamp);
    }

    private String fetch(String url, String[] title, String vpnLogin, int port) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "v2rayNG/1.10.19");
        headers.put("Accept", "*/*");
        headers.put("x-hwid", hwid());
        headers.put("x-device-os", "Android");
        headers.put("x-ver-os", Build.VERSION.RELEASE);
        headers.put("x-device-model", (Build.MANUFACTURER + " " + Build.MODEL).trim());
        headers.put("x-app-version", "Dash/1.7");
        if (vpnLogin != null) {
            try (Fetch f = Fetch.subscription(url, port, vpnLogin, headers, prefs.allowHttpSubs())) {
                String body = f.subscriptionBody();
                title[0] = profileTitle(f.responseHeader("profile-title"));
                title[1] = f.responseHeader("subscription-userinfo");
                return body;
            }
        }
        URL target = new URL(url);
        for (int redirects = 0; redirects <= 5; redirects++) {
            String protocol = target.getProtocol();
            if (!"https".equals(protocol) && !("http".equals(protocol) && Subs.isCleartext(url) && prefs.allowHttpSubs())) {
                throw new java.io.IOException("Для подписки нужен HTTPS. HTTP можно разрешить в настройках подписок");
            }
            HttpURLConnection c = (HttpURLConnection) target.openConnection();
            c.setInstanceFollowRedirects(false);
            try {
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                for (Map.Entry<String, String> header : headers.entrySet())
                    c.setRequestProperty(header.getKey(), header.getValue());
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.isEmpty()) throw new java.io.IOException("Нет адреса перенаправления");
                    target = new URL(target, location);
                    continue;
                }
                if (code >= 400 && code < 500) throw new Fetch.ClientError(code);
                if (code != 200) throw new Exception("HTTP " + code);
                String body;
                try (InputStream in = c.getInputStream()) {
                    body = Fetch.readSubscription(in);
                }
                title[0] = profileTitle(c.getHeaderField("profile-title"));
                if (title.length > 1) title[1] = c.getHeaderField("subscription-userinfo");
                return body;
            } finally {
                c.disconnect();
            }
        }
        throw new java.io.IOException("Слишком много перенаправлений подписки");
    }

    /** profile-title header: plain text or "base64:…". */
    private static String profileTitle(String h) {
        if (h == null) return "";
        h = h.trim();
        if (h.startsWith("base64:")) {
            try {
                h = new String(android.util.Base64.decode(h.substring(7).trim(), android.util.Base64.DEFAULT), "UTF-8").trim();
            } catch (Exception e) {
                return "";
            }
        }
        return h.length() > 40 ? h.substring(0, 40) : h;
    }

    /** Stable per-device id (ANDROID_ID is fixed for this app on this device). */
    private String hwid() {
        String id = android.provider.Settings.Secure.getString(getContentResolver(),
                android.provider.Settings.Secure.ANDROID_ID);
        if (id == null || id.isEmpty()) {
            id = prefs.hwid();
            if (id.isEmpty()) { id = randomHex(8); prefs.hwid(id); }
        }
        return id;
    }

    /** Panels answer with fake entries (0.0.0.0, port 1) carrying a message. Returns that message or null. */
    static String stubReason(List<Server> list) {
        if (list.isEmpty()) return null;
        for (Server s : list) {
            Object host = s.xray != null ? s.host : s.outbound.get("server");
            Object port = s.xray != null ? Integer.valueOf(443) : s.outbound.get("server_port");
            String h = host == null ? "" : host.toString();
            int p = port instanceof Number ? ((Number) port).intValue() : 0;
            boolean fake = h.isEmpty() || h.equals("0.0.0.0") || h.startsWith("127.") || h.equals("::") || p <= 1;
            if (!fake) return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Server s : list) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(s.name);
        }
        return sb.toString();
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }


    /* ---------- notification: server, time and speed; on Android 16 also a Live Update (Samsung Now Bar) ---------- */

    private ScheduledExecutorService ticker;
    private volatile long tickDown = -1, downRate, upRate;
    private String lastNotif = "";

    /** Sample notification speed only while the screen is active. */
    private void startTicker() {
        tickDown = -1;
        downRate = upRate = 0;
        lastNotif = "";
        liveLogged = false;
        ticker = Executors.newSingleThreadScheduledExecutor();
        final android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        ticker.scheduleWithFixedDelay(new Runnable() {
            private long tickUp, tickAt;
            private Clash previous;

            @Override public void run() {
                Clash c = clash;
                if (!running || c == null || AppState.vpn != AppState.ON || (pm != null && !pm.isInteractive())) {
                    previous = null;
                    tickDown = -1;
                    return;
                }
                long now = android.os.SystemClock.elapsedRealtime();
                if (pm != null && pm.isPowerSaveMode() && previous == c && now - tickAt < 10000) return;
                try {
                    long[] t = c.totals();
                    if (!running || c != clash || AppState.vpn != AppState.ON) return;
                    now = android.os.SystemClock.elapsedRealtime();
                    if (previous == c && tickDown >= 0 && t[0] >= tickDown && t[1] >= tickUp && now > tickAt) {
                        downRate = (t[0] - tickDown) * 1000 / (now - tickAt);
                        upRate = (t[1] - tickUp) * 1000 / (now - tickAt);
                    } else {
                        downRate = upRate = 0;
                    }
                    previous = c;
                    tickDown = t[0];
                    tickUp = t[1];
                    tickAt = now;
                    updateNotification();
                } catch (Exception ignored) {
                    previous = null;
                    tickDown = -1;
                }
            }
        }, 2, 2, TimeUnit.SECONDS);
    }

    private Notification notification(String text) {
        return notification(getString(R.string.app_name), text, 0, false);
    }

    private Notification notification(String title, String text, long when, boolean paused) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "VPN", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (when > 0) {
            // the system counts by itself: time connected, or the pause's countdown; the status bar chip shows it
            b.setWhen(when).setShowWhen(true).setUsesChronometer(true);
            if (paused) b.setChronometerCountDown(true);
        } else {
            b.setShowWhen(false);
        }
        if (paused) {
            b.addAction(action("Продолжить", ACTION_START, 2));
        } else if (AppState.vpn == AppState.ON) {
            b.addAction(action("Пауза", ACTION_PAUSE, 3));
            b.addAction(action("Переключить", ACTION_SWITCH, 4));
        }
        b.addAction(action("Отключить", ACTION_STOP, 1));
        b.setCategory(Notification.CATEGORY_SERVICE);
        LiveUpdate.request(this, b);
        if (paused) LiveUpdate.chip(b, "Пауза");
        else if (when == 0) LiveUpdate.chip(b, AppState.vpn == AppState.WAITING ? "Ожид." : "Подкл.");
        return b.build();
    }

    private Notification.Action action(String label, String act, int code) {
        Intent i = new Intent(this, BoxVpnService.class).setAction(act);
        PendingIntent p = PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, label, p).build();
    }

    private void updateNotification() {
        String title = getString(R.string.app_name), text;
        long when = 0;
        if (AppState.vpn == AppState.ON) {
            String name = AppState.serverName.isEmpty() ? "Подключено" : AppState.serverName;
            title = (AppState.pinned.isEmpty() ? "⚡ " : "") + name;
            text = since(System.currentTimeMillis() - AppState.since);
            if (tickDown >= 0) text += " · ↑ " + Stats.rate(upRate) + "  ↓ " + Stats.rate(downRate);
            when = AppState.since;
        } else if (AppState.vpn == AppState.WAITING) {
            text = AppState.wl == AppState.WL_NONET ? "Ожидание сети" : "Нет ответа, ожидание";
        } else {
            text = "Подключение…";
        }
        String key = title + "|" + text + "|" + AppState.vpn;
        synchronized (this) {
            // after stopVpn the notification is gone; posting it again would leave a stray one
            if (key.equals(lastNotif) || !running) return;
            lastNotif = key;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            Notification n = notification(title, text, when, false);
            nm.notify(NOTIFY_ID, n);
            if (AppState.vpn == AppState.ON && !liveLogged && LiveUpdate.supported()) {
                liveLogged = true;
                final Boolean ok = LiveUpdate.promotable(n);
                // the system decides a moment after notify, so look a little later
                try {
                    ticker.schedule(new Runnable() {
                        @Override public void run() {
                            AppState.log("Живое уведомление: подходит " + (ok == null ? "?" : ok ? "да" : "нет")
                                    + " · " + LiveUpdate.status(BoxVpnService.this, NOTIFY_ID));
                        }
                    }, 1, TimeUnit.SECONDS);
                } catch (java.util.concurrent.RejectedExecutionException ignored) {
                }
            }
        }
    }

    private boolean liveLogged;

    /** "<1 мин", "12 мин", "1 ч 5 мин". */
    private static String since(long ms) {
        long m = Math.max(0, ms) / 60000;
        if (m < 1) return "<1 мин";
        if (m < 60) return m + " мин";
        return m / 60 + " ч " + m % 60 + " мин";
    }

    /* ---------- pause from the notification: VPN off for 5 minutes, then back on by itself ---------- */

    private final AlarmManager.OnAlarmListener resume = new AlarmManager.OnAlarmListener() {
        @Override public void onAlarm() {
            if (AppState.pausedUntil == 0) return;
            AppState.pausedUntil = 0;
            AppState.log("Пауза закончилась");
            if (!running) {
                startForeground(NOTIFY_ID, notification("Подключение…"));
                startVpn();
            }
        }
    };

    private void pause() {
        if (!running) {
            if (AppState.pausedUntil == 0 && lockPfd == null) stopSelf(); // an old notification: keep the lock
            return;
        }
        stopVpn("Пауза на " + PAUSE_MS / 60000 + " минут", true);
        AppState.pausedUntil = System.currentTimeMillis() + PAUSE_MS;
        AppState.changed();
        // the service stays in the foreground, so turning the VPN back on needs no start from the background
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + PAUSE_MS,
                "dash-resume", resume, null);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIFY_ID, pauseNotification());
    }

    private Notification pauseNotification() {
        return notification("Пауза", "VPN включится сам через " + PAUSE_MS / 60000 + " минут", AppState.pausedUntil, true);
    }

    private void cancelPause() {
        if (AppState.pausedUntil == 0) return;
        AppState.pausedUntil = 0;
        ((AlarmManager) getSystemService(Context.ALARM_SERVICE)).cancel(resume);
        AppState.changed();
    }
}
