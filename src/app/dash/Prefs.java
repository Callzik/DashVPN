package app.dash;

import android.content.Context;
import android.content.SharedPreferences;

public final class Prefs {
    public static final String MODE_WL = "wl";
    public static final String MODE_NET = "net";

    private final SharedPreferences p;

    public Prefs(Context c) {
        p = c.getSharedPreferences("main", Context.MODE_PRIVATE);
    }

    String startHint(String bucket) {
        return bucket.isEmpty() ? "" : p.getString(bucket, "");
    }

    void startHint(String bucket, String value) {
        if (bucket.isEmpty()) return;
        if (value.isEmpty()) p.edit().remove(bucket).apply();
        else p.edit().putString(bucket, value).apply();
    }

    /* ---------- subscriptions (several links) ---------- */

    public boolean allowHttpSubs() { return p.getBoolean("allow_http_subs", false); }
    public void allowHttpSubs(boolean allow) {
        p.edit().putBoolean("allow_http_subs", allow).remove("sub_updated").apply();
    }

    /** All subscription links / keys, in the order they were added. */
    public synchronized java.util.List<String> subUrls() {
        java.util.List<String> out = new java.util.ArrayList<>();
        String j = p.getString("subs", null);
        if (j == null) {
            // migrate from the single-subscription versions
            String old = p.getString("sub_url", "").trim();
            SharedPreferences.Editor e = p.edit();
            if (!old.isEmpty()) {
                out.add(old);
                String cache = p.getString("sub_cache", "");
                if (!cache.isEmpty()) e.putString("cache:" + old, cache);
            }
            e.putString("subs", new org.json.JSONArray(out).toString()).remove("sub_url").remove("sub_cache").apply();
            return out;
        }
        try {
            org.json.JSONArray a = new org.json.JSONArray(j);
            for (int i = 0; i < a.length(); i++) {
                String u = a.optString(i, "").trim();
                if (!u.isEmpty() && !out.contains(u)) out.add(u);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private synchronized void subUrls(java.util.List<String> v) {
        p.edit().putString("subs", new org.json.JSONArray(v).toString()).apply();
    }

    /** First subscription or "" — used to know whether anything is set up. */
    public String subUrl() {
        java.util.List<String> l = subUrls();
        return l.isEmpty() ? "" : l.get(0);
    }

    /** Adds a subscription; false when it is already there. */
    public synchronized boolean addSub(String url) {
        url = url.trim();
        java.util.List<String> l = subUrls();
        if (url.isEmpty() || l.contains(url)) return false;
        l.add(url);
        subUrls(l);
        return true;
    }

    public synchronized void removeSub(String url) {
        java.util.List<String> l = subUrls();
        l.remove(url);
        subUrls(l);
        p.edit().remove("cache:" + url).remove("name:" + url).remove("info:" + url).remove("remind:" + url).apply();
    }

    public String subCache(String url) { return p.getString("cache:" + url, ""); }
    public void subCache(String url, String body) { p.edit().putString("cache:" + url, body).apply(); }

    /** Name the panel gave the subscription (profile-title), "" when unknown. */
    public String subName(String url) { return p.getString("name:" + url, ""); }
    public void subName(String url, String name) { p.edit().putString("name:" + url, name).apply(); }

    /** The panel's subscription-userinfo header as last downloaded, "" when it sent none. */
    public String subInfo(String url) { return p.getString("info:" + url, ""); }
    /** False until a download made by 2.8.0 or newer has looked for the header. */
    public boolean hasSubInfo(String url) { return p.contains("info:" + url); }
    public void subInfo(String url, String h) { p.edit().putString("info:" + url, h).apply(); }

    /** "expire:days" of the last end-of-subscription reminder shown. */
    public String subReminded(String url) { return p.getString("remind:" + url, ""); }
    public void subReminded(String url, String key) { p.edit().putString("remind:" + url, key).apply(); }

    public long subUpdated() { return p.getLong("sub_updated", 0); }
    public void markSubUpdated() { p.edit().putLong("sub_updated", System.currentTimeMillis()).apply(); }
    /** A download failed: the saved copy serves for retryMs more, then the next check or connect tries again. */
    public void markSubRetry(long refreshMs, long retryMs) {
        p.edit().putLong("sub_updated", System.currentTimeMillis() - refreshMs + retryMs).apply();
    }
    public void resetSubUpdated() { p.edit().remove("sub_updated").apply(); }

    public String mode() { return p.getString("mode", MODE_WL); }
    public void mode(String v) { p.edit().putString("mode", v).apply(); }

    public boolean ruDirect() { return p.getBoolean("ru_direct", true); }
    public void ruDirect(boolean v) { p.edit().putBoolean("ru_direct", v).apply(); }

    public boolean dnsFilter() { return p.getBoolean("dns_filter", false); }
    public void dnsFilter(boolean v) { p.edit().putBoolean("dns_filter", v).apply(); }

    public boolean blockedVpn() { return p.getBoolean("blocked_vpn", true); }
    public void blockedVpn(boolean v) { p.edit().putBoolean("blocked_vpn", v).apply(); }

    /* ---------- VPN for hotspot clients: a password-protected local proxy ---------- */

    public static final int SHARE_PORT = 10808;

    public boolean shareProxy() { return p.getBoolean("share_proxy", false); }
    public void shareProxy(boolean v) { p.edit().putBoolean("share_proxy", v).apply(); }

    public String shareUser() { return shareCred("share_user", 4); }
    public String sharePass() { return shareCred("share_pass", 8); }

    /** New login and password, e.g. when they leaked to someone else. */
    public void resetShareCreds() { p.edit().remove("share_user").remove("share_pass").apply(); }

    private synchronized String shareCred(String key, int bytes) {
        String v = p.getString(key, "");
        if (v.isEmpty()) {
            byte[] b = new byte[bytes];
            new java.security.SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format(java.util.Locale.ROOT, "%02x", x & 0xff));
            v = sb.toString();
            p.edit().putString(key, v).apply();
        }
        return v;
    }

    /** Sites that go around the VPN, normalized by Sites, in the order they were added. */
    public java.util.List<String> directSites() { return Sites.parse(p.getString("direct_sites", "")); }
    public void directSites(java.util.List<String> v) {
        StringBuilder b = new StringBuilder();
        for (String s : v) b.append(s).append('\n');
        p.edit().putString("direct_sites", b.toString()).apply();
    }

    /** Apps that go around the VPN (package names). */
    public java.util.Set<String> excludedApps() {
        return new java.util.HashSet<>(p.getStringSet("excluded_apps", new java.util.HashSet<String>()));
    }
    public void excludedApps(java.util.Set<String> v) {
        p.edit().putStringSet("excluded_apps", new java.util.HashSet<>(v)).apply();
    }

    /** Apps that may reach the internet only through the VPN: while Dash is off they get no network (package names). */
    public java.util.Set<String> lockedApps() {
        return new java.util.HashSet<>(p.getStringSet("locked_apps", new java.util.HashSet<String>()));
    }
    public void lockedApps(java.util.Set<String> v) {
        p.edit().putStringSet("locked_apps", new java.util.HashSet<>(v)).apply();
    }

    /** The service holds only the lock for those apps (VPN off): what to bring back when the system restarts it. */
    public boolean lockIdle() { return p.getBoolean("lock_idle", false); }
    public void lockIdle(boolean v) { p.edit().putBoolean("lock_idle", v).apply(); }

    /** Servers the user turned off (by name). */
    public java.util.Set<String> offServers() {
        return new java.util.HashSet<>(p.getStringSet("off_servers", new java.util.HashSet<String>()));
    }
    public void offServers(java.util.Set<String> v) {
        p.edit().putStringSet("off_servers", new java.util.HashSet<>(v)).apply();
    }

    /** Group the user chose per server name: regular, lte or both. Stored as "name\trole". */
    public java.util.Map<String, String> serverRoles() {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        for (String e : p.getStringSet("server_roles", new java.util.HashSet<String>())) {
            int t = e.lastIndexOf('\t');
            if (t > 0) out.put(e.substring(0, t), e.substring(t + 1));
        }
        return out;
    }
    public void serverSelection(java.util.Map<String, String> m, java.util.Set<String> off, String pin) {
        java.util.Set<String> set = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, String> e : m.entrySet()) set.add(e.getKey() + "\t" + e.getValue());
        p.edit().putStringSet("server_roles", set).putStringSet("off_servers", new java.util.HashSet<>(off))
                .putString("pinned", pin).apply();
    }

    /** Name of the server chosen by hand, empty = automatic. */
    public String pinned() { return p.getString("pinned", ""); }
    public void pinned(String v) { p.edit().putString("pinned", v).apply(); }

    public String hwid() { return p.getString("hwid", ""); }
    public void hwid(String v) { p.edit().putString("hwid", v).apply(); }

    public boolean askedNotifications() { return p.getBoolean("asked_notif", false); }
    public void askedNotifications(boolean v) { p.edit().putBoolean("asked_notif", v).apply(); }

    /** Main screen tiles in order, "!" before an id = hidden; null = never customised. */
    public String homeTiles() { return p.getString("home_tiles", null); }
    public void homeTiles(String v) { p.edit().putString("home_tiles", v).apply(); }
    // grid layout of the main screen tiles (Tiles); home_tiles is the old ordered list, read once to migrate
    public String homeGrid() { return p.getString("home_grid", null); }
    public void homeGrid(String v) { p.edit().putString("home_grid", v).apply(); }

    /** versionCode of the build whose "что нового" the user has already seen, 0 = never shown. */
    public int lastSeenVersion() { return p.getInt("last_seen_version", 0); }
    public void lastSeenVersion(int v) { p.edit().putInt("last_seen_version", v).apply(); }
}
