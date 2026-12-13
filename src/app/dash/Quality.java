package app.dash;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Process-local observations. Only a successful file transfer qualifies a server for a fast start. */
final class Quality {
    static final long MINUTE = 60000L;
    private static final class Sample {
        long start, loaded, failed;
        int ping, successes, failures;
        double mbps;
    }
    private final Map<String, Sample> samples = new LinkedHashMap<>();

    static String fingerprint(Server s) {
        try {
            // Exclude the generated srvN and Xray's per-launch local SOCKS credentials.
            Map<String, Object> config = new LinkedHashMap<>(s.xray == null ? s.outbound : s.xray);
            config.remove("tag");
            byte[] data = Json.write(Json.arr(config, s.xrayDeps)).getBytes(StandardCharsets.UTF_8);
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception ignored) {
            return "";
        }
    }

    private Sample sample(String key, long now, boolean create) {
        if (key.isEmpty()) return null;
        Sample s = samples.get(key);
        if (s != null && (now < s.start || now - s.start >= 30 * MINUTE)) {
            samples.remove(key);
            s = null;
        }
        if (s == null && create) {
            if (samples.size() >= 128) samples.remove(samples.keySet().iterator().next());
            s = new Sample();
            s.start = now;
            samples.put(key, s);
        }
        return s;
    }

    synchronized void speed(String key, double mbps, long now) {
        Sample s = sample(key, now, true);
        if (s != null) s.mbps = mbps;
    }

    synchronized void record(String key, boolean ok, int ping, long now) {
        Sample s = sample(key, now, true);
        if (s == null) return;
        if (ok) {
            s.loaded = now;
            s.ping = ping;
            s.successes++;
        } else {
            s.failed = now;
            s.failures++;
        }
    }

    synchronized long interval(String key, long now) {
        Sample s = sample(key, now, false);
        return (s != null && s.failures > 0 && now - s.failed < 10 * MINUTE ? 2 : 5) * MINUTE;
    }

    // A restart hint stores only the timestamp and config fingerprint. Live statistics
    // use elapsed time and a specific network handle, so never serialize them.
    static String bucket(String transport, String group) {
        return "wifi".equals(transport) || "cell".equals(transport)
                ? "start_v1:" + transport + ":" + group : "";
    }

    static Server remembered(List<Server> servers, String hint, boolean lte, long wallTime) {
        int split = hint.indexOf(':');
        if (split <= 0) return null;
        try {
            long saved = Long.parseLong(hint.substring(0, split));
            if (saved <= 0 || wallTime < saved || wallTime - saved >= 1440 * MINUTE) return null;
        } catch (NumberFormatException ignored) {
            return null;
        }
        String id = hint.substring(split + 1);
        if (id.isEmpty()) return null;
        for (Server server : servers) {
            if (eligible(server, lte) && id.equals(server.fingerprint)) return server;
        }
        return null;
    }

    private static boolean eligible(Server server, boolean lte) {
        return server.group != Server.EXCLUDED && (lte ? server.group == Server.LTE || server.both
                : server.group == Server.REGULAR);
    }

    private static boolean healthy(Sample s) {
        return s.loaded > s.failed && s.failures < s.successes && s.ping <= 500
                && !(s.mbps > 0 && s.mbps < 1);
    }

    synchronized String updateHint(String old, Server server, String key, long now, long wallTime, boolean loaded) {
        if (server == null || server.fingerprint.isEmpty() || key.isEmpty()) return old;
        Sample s = sample(key, now, false);
        if (loaded && s != null && healthy(s)) return wallTime + ":" + server.fingerprint;
        return old.endsWith(":" + server.fingerprint) ? "" : old;
    }

    synchronized Server recent(List<Server> servers, String scope, boolean lte, long now) {
        if (scope.isEmpty()) return null;
        Server choice = null;
        long newest = 0;
        for (Server server : servers) {
            if (!eligible(server, lte)) continue;
            Sample s = sample(server.key(scope), now, false);
            if (s == null || s.loaded <= newest || now - s.loaded >= 10 * MINUTE || !healthy(s)) continue;
            newest = s.loaded;
            choice = server;
        }
        return choice;
    }
}
