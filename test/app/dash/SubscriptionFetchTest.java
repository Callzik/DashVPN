package app.dash;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.Map;
import java.util.List;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Loopback proxy only. The test hostname cannot resolve through direct DNS. */
public class SubscriptionFetchTest {
    private static final String LINK = "http://panel.invalid:8080/start?key=test";
    private static final Map<String, String> HEADERS = Collections.singletonMap("x-hwid", "sample");

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void reply(ServerSocket proxy, String path, String response) throws Exception {
        try (Socket s = proxy.accept()) {
            s.setSoTimeout(3000);
            String connect = Fetch.head(s.getInputStream());
            check(connect.startsWith("CONNECT panel.invalid:8080 HTTP/1.1"));
            check("Basic ZGFzaDpwYXNz".equals(Fetch.header(connect, "Proxy-Authorization")));
            s.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".getBytes("UTF-8"));
            String request = Fetch.head(s.getInputStream());
            check(request.startsWith("GET " + path + " HTTP/1.1"));
            check("panel.invalid:8080".equals(Fetch.header(request, "Host")));
            check("sample".equals(Fetch.header(request, "x-hwid")));
            check(Fetch.header(request, "Proxy-Authorization") == null);
            s.getOutputStream().write(response.getBytes("UTF-8"));
        }
    }

    public static void main(String[] args) throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
            proxy.setSoTimeout(4000);
            int port = proxy.getLocalPort();
            FutureTask<Void> server = new FutureTask<>(() -> {
                reply(proxy, "/start?key=test", "HTTP/1.1 302 Found\r\nLocation: /next\r\n\r\n");
                reply(proxy, "/next", "HTTP/1.1 200 OK\r\nProfile-Title: Test\r\nSubscription-Userinfo: total=42\r\nTransfer-Encoding: chunked\r\n\r\n4\r\ndata\r\n0\r\n\r\n");
                reply(proxy, "/start?key=test", "HTTP/1.1 200 OK\r\nContent-Length: 12\r\n\r\nshort");
                return null;
            });
            new Thread(server).start();
            try {
                Fetch.subscription(LINK, port, "dash:pass", HEADERS, false);
                throw new AssertionError("HTTP without consent");
            } catch (IOException expected) { }
            try (Fetch f = Fetch.subscription(LINK, port, "dash:pass", HEADERS, true)) {
                check("Test".equals(f.responseHeader("profile-title")));
                check("total=42".equals(f.responseHeader("Subscription-Userinfo")));
                check("data".equals(f.subscriptionBody()));
            }
            try (Fetch f = Fetch.subscription(LINK, port, "dash:pass", HEADERS, true)) {
                f.subscriptionBody();
                throw new AssertionError("accepted partial body");
            } catch (IOException expected) { }
            server.get(5, TimeUnit.SECONDS);
        }
        List<String> routes = SubRoutes.plan(true, "a", Arrays.asList("a","cold","b","c","d"),
                Collections.singletonMap("c", 30), new HashSet<>(Arrays.asList("cold")));
        check(routes.equals(Arrays.asList("dash", "c", "b")));
        check(SubRoutes.plan(false, "", null, null, null).equals(Arrays.asList(null, "dash")));
        List<String> calls = new ArrayList<>();
        SubRoutes.Response result = SubRoutes.download(routes, true, tag -> {
            calls.add(tag);
            if ("dash".equals(tag)) throw new IOException("timeout");
            SubRoutes.Response r = new SubRoutes.Response();
            r.body = "valid";
            return r;
        });
        check("valid".equals(result.body) && calls.equals(Arrays.asList("dash", "c")));
        calls.clear();
        try {
            SubRoutes.download(routes, true, tag -> { calls.add(tag); throw new Fetch.ClientError(429); });
            throw new AssertionError();
        } catch (Fetch.ClientError expected) { check(calls.size() == 1); }
        calls.clear();
        try {
            SubRoutes.download(routes, false, tag -> { calls.add(tag); throw new IOException(); });
            throw new AssertionError();
        } catch (IOException expected) { check(calls.equals(Collections.singletonList("dash"))); }
        System.out.println("SubscriptionFetchTest passed");
    }
}
