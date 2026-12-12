package app.dash;

import java.util.Arrays;
import java.util.List;

public final class QualityTest {
    private static Server server(String tag, String host) {
        Server s = new Server();
        s.tag = tag;
        s.outbound = Json.obj("type", "trojan", "server", host, "tag", tag, "password", "test");
        s.fingerprint = Quality.fingerprint(s);
        return s;
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        long t = Quality.MINUTE;
        Server old = server("srv1", "one.example"), moved = server("srv2", "one.example");
        Server other = server("srv1", "other.example");
        List<Server> list = Arrays.asList(other, moved);
        Quality q = new Quality();
        String key = old.key("wifi");
        check(!key.isEmpty() && key.equals(moved.key("wifi")) && !key.equals(other.key("wifi")));
        q.speed(key, 25, t);
        check(q.recent(list, "wifi", false, t) == null);
        q.record(key, true, 80, t);
        check(q.recent(list, "wifi", false, t + 1) == moved);
        check(q.recent(list, "cell", false, t + 1) == null);
        check(q.recent(list, "wifi", true, t + 1) == null);
        moved.group = Server.EXCLUDED;
        check(q.recent(list, "wifi", false, t + 2) == null);
        moved.group = Server.REGULAR;
        q.speed(key, 0.3, t + 3);
        check(q.recent(list, "wifi", false, t + 4) == null);
        q.speed(key, 20, t + 5);
        q.record(key, false, 0, t + 6);
        check(q.recent(list, "wifi", false, t + 7) == null);
        check(q.interval(key, t + 7) == 2 * t && q.interval(key, 12 * t) == 5 * t);
        q.record(key, true, 50, 13 * t);
        check(q.recent(list, "wifi", false, 23 * t) == null);
        q.record(key, true, 50, 30 * t);
        check(q.recent(list, "wifi", false, 31 * t) == null);
        System.out.println("QualityTest: ok");
    }
}
