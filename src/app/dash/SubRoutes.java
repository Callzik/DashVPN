package app.dash;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** null = direct, dash = current selector, other tags = isolated speed-in outbounds. */
final class SubRoutes {
    static List<String> plan(boolean restricted, String current, List<String> members,
                             Map<String, Integer> delays, Set<String> frozen) {
        List<String> routes = new ArrayList<>();
        if (!restricted) routes.add(null);
        routes.add("dash");
        if (current.isEmpty()) return routes;
        Set<String> skip = new HashSet<>(frozen);
        skip.add(current);
        int count = 0;
        for (String tag : Speed.spares(members, delays, skip)) {
            if (routes.contains(tag)) continue;
            routes.add(tag);
            if (++count == 2) break;
        }
        return routes;
    }

    static final class Response {
        String body;
        String[] title = new String[2];
        boolean stale;
    }

    interface Request {
        Response get(String tag) throws Exception;
    }

    static Response download(List<String> routes, boolean https, Request request) throws Exception {
        Exception last = new IOException("Нет соединения");
        for (String tag : routes) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            try {
                return request.get(tag);
            } catch (Exception e) {
                if (!https || e instanceof InterruptedException || e instanceof Fetch.ClientError) throw e;
                last = e;
            }
        }
        throw last;
    }
}
