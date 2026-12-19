package app.dash;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Several subscriptions merged into one server list. */
public final class Subs {
    public static final class Entry {
        public String url, name, body;
        /** The download failed and the saved copy is used instead. */
        public boolean stale;
    }

    private Subs() {}

    public static boolean anyStale(List<Entry> entries) {
        for (Entry e : entries) if (e.stale) return true;
        return false;
    }

    public static boolean isHttp(String url) {
        return isCleartext(url) || url.regionMatches(true, 0, "https://", 0, 8);
    }

    public static boolean isCleartext(String url) {
        return url.regionMatches(true, 0, "http://", 0, 7);
    }

    /** Readable name: the panel's profile-title, else the host, else the key type. */
    public static String label(Prefs prefs, String url) {
        String n = prefs.subName(url);
        if (!n.isEmpty()) return n;
        if (isHttp(url)) {
            try {
                String h = new URI(url).getHost();
                if (h != null && !h.isEmpty()) return h;
            } catch (Exception ignored) {
            }
            return "Подписка";
        }
        int i = url.indexOf("://");
        return i > 0 ? "Ключ " + url.substring(0, i) : "Ключ";
    }

    /** What is saved on the phone, without network. */
    public static List<Entry> cached(Prefs prefs) {
        List<Entry> out = new ArrayList<>();
        for (String url : prefs.subUrls()) {
            Entry e = new Entry();
            e.url = url;
            e.name = label(prefs, url);
            e.body = isHttp(url) ? prefs.subCache(url) : url;
            if (!e.body.isEmpty()) out.add(e);
        }
        return out;
    }

    /** The user's group choices and turned-off servers, applied to a freshly parsed list. */
    public static List<Server> arrange(List<Server> list, Prefs prefs) {
        return applyOff(applyRoles(list, prefs.serverRoles()), prefs.offServers());
    }

    /** Moves servers to the group the user chose: regular, LTE or both. */
    public static List<Server> applyRoles(List<Server> list, java.util.Map<String, String> roles) {
        for (Server s : list) {
            String r = roles.get(s.name);
            if (r == null) continue;
            if (r.equals("regular")) { s.group = Server.REGULAR; s.both = false; }
            else if (r.equals("lte")) { s.group = Server.LTE; s.both = false; }
            else if (r.equals("both")) { s.group = Server.REGULAR; s.both = true; }
            else continue;
            s.excludeReason = null;
        }
        return list;
    }

    /** Marks servers the user turned off: they stay listed but get no place in the core. */
    public static List<Server> applyOff(List<Server> list, java.util.Set<String> off) {
        for (Server s : list) {
            s.origGroup = s.group;
            if (s.group != Server.EXCLUDED && off.contains(s.name)) {
                s.off = true;
                s.group = Server.EXCLUDED;
                s.excludeReason = "Отключён вручную";
            }
        }
        return list;
    }

    /**
     * Parses every subscription and joins the servers. Server names stay unique across subscriptions
     * (the manual choice is stored by name) and tags are renumbered so they never clash.
     * Subscriptions that are only a panel stub go to {@code stubs} as "name: message".
     */
    public static List<Server> merge(List<Entry> entries, List<String> warnings, List<String> stubs) {
        List<Server> out = new ArrayList<>();
        for (Entry e : entries) {
            List<String> w = new ArrayList<>();
            List<Server> list = SubParser.parse(e.body, w);
            for (String x : w) warnings.add(e.name + ": " + x);
            String stub = BoxVpnService.stubReason(list);
            if (stub != null) {
                stubs.add(e.name + ": «" + stub + "»");
                continue;
            }
            String source = java.util.UUID.nameUUIDFromBytes(e.url.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            for (Server s : list) {
                if (!s.profileId.isEmpty()) {
                    s.profileId = java.util.UUID.nameUUIDFromBytes((source + s.profileId)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                }
                s.sub = e.name;
                out.add(s);
            }
        }
        Set<String> names = new HashSet<>();
        int n = 0;
        for (Server s : out) {
            String base = s.name, name = base;
            for (int k = 2; names.contains(name); k++) name = base + " (" + k + ")";
            s.name = name;
            names.add(name);
            n++;
            s.tag = "srv" + n;
            s.outbound.put("tag", s.tag);
        }
        return out;
    }
}
