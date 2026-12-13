package app.dash;

import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.Locale;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * GET for subscriptions and the updater, either directly or through the core's local proxy (probe-in), so that
 * GitHub is reached via the VPN server when the provider blocks it. Dash itself is excluded from the tunnel.
 */
final class Fetch implements Closeable {
    final InputStream in;
    final long length; // -1 if unknown
    private final Closeable conn;
    private String responseHeaders;
    private String location; // redirect target, proxied requests only

    private Fetch(InputStream in, long length, Closeable conn) {
        this.in = in;
        this.length = length;
        this.conn = conn;
    }

    @Override public void close() {
        try {
            conn.close();
        } catch (Exception ignored) {
        }
    }

    /** Follows redirects. login ("user:pass" of the local proxy) == null means a direct request. */
    static Fetch open(String url, String accept, int proxyPort, String login, int readTimeout) throws Exception {
        if (login == null) return direct(url, accept, readTimeout);
        for (int hop = 0; hop < 5; hop++) {
            Fetch f = proxied(url, accept, proxyPort, login, readTimeout, null, false);
            if (f.location == null) return f;
            f.close();
            url = new URL(new URL(url), f.location).toString();
        }
        throw new IOException("слишком много перенаправлений");
    }

    /** Small text body (version.json). */
    static String text(String url, String accept, int proxyPort, String login) throws Exception {
        try (Fetch f = open(url, accept, proxyPort, login, 15000)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = f.in.read(buf)) > 0) {
                b.write(buf, 0, n);
                if (b.size() > 256 * 1024) throw new IOException("слишком большой ответ");
            }
            return b.toString("UTF-8");
        }
    }

    private static Fetch direct(String url, String accept, int readTimeout) throws Exception {
        final HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(readTimeout);
        h.setUseCaches(false);
        h.setInstanceFollowRedirects(true);
        h.setRequestProperty("User-Agent", "Dash");
        h.setRequestProperty("Accept", accept);
        int code = h.getResponseCode();
        if (code != 200) {
            h.disconnect();
            throw new IOException("HTTP " + code);
        }
        return new Fetch(h.getInputStream(), h.getContentLengthLong(), new Closeable() {
            @Override public void close() { h.disconnect(); }
        });
    }

    static final class ClientError extends IOException {
        ClientError(int code) { super("HTTP " + code); }
    }

    /** The caller must supply a live proxy login. Never retry a restricted request directly. */
    static Fetch subscription(String url, int port, String login, java.util.Map<String, String> headers,
                              boolean allowHttp) throws Exception {
        if (login == null || login.isEmpty() || headers == null) throw new IOException("VPN не подключён");
        URL target = new URL(url);
        allowHttp &= "http".equals(target.getProtocol());
        for (int hop = 0; hop <= 5; hop++) {
            Fetch f = proxied(target.toString(), "*/*", port, login, 15000, headers, allowHttp);
            if (f.location == null) return f;
            f.close();
            target = new URL(target, f.location);
        }
        throw new IOException("Слишком много перенаправлений подписки");
    }

    String responseHeader(String name) { return header(responseHeaders, name); }

    String subscriptionBody() throws IOException {
        InputStream body = "gzip".equalsIgnoreCase(responseHeader("Content-Encoding"))
                ? new java.util.zip.GZIPInputStream(in) : in;
        return readSubscription(body);
    }

    static String readSubscription(InputStream body) throws IOException {
        java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = body.read(buf)) != -1) {
            if (data.size() + n > 20 * 1024 * 1024) throw new IOException("Слишком большая подписка");
            data.write(buf, 0, n);
        }
        String result = data.toString("UTF-8");
        if (result.trim().isEmpty()) throw new IOException("Пустая подписка");
        return result;
    }

    private static Fetch proxied(String url, String accept, int port, String login, int readTimeout,
                                 java.util.Map<String, String> headers, boolean allowHttp) throws Exception {
        URL u = new URL(url);
        boolean tls = "https".equals(u.getProtocol());
        if (!tls && !(allowHttp && "http".equals(u.getProtocol()))) throw new IOException("Требуется HTTPS");
        String host = u.getHost();
        int hp = u.getPort() > 0 ? u.getPort() : u.getDefaultPort();
        String file = u.getFile();
        if (!file.startsWith("/")) file = "/" + file;
        if (host.isEmpty() || !host.matches("[^\\s]+") || file.indexOf('\r') >= 0 || file.indexOf('\n') >= 0)
            throw new IOException("Недопустимый адрес");
        String authority = host + (hp == u.getDefaultPort() ? "" : ":" + hp);
        StringBuilder fields = new StringBuilder();
        if (headers == null) fields.append("User-Agent: Dash\r\nAccept: ").append(accept).append("\r\n");
        else for (java.util.Map.Entry<String, String> field : headers.entrySet()) {
            String value = field.getValue();
            if (!field.getKey().matches("[A-Za-z0-9-]+") || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)
                throw new IOException("Недопустимый заголовок");
            fields.append(field.getKey()).append(": ").append(value).append("\r\n");
        }
        String auth = java.util.Base64.getEncoder().encodeToString(login.getBytes("UTF-8"));
        Socket so = new Socket();
        try {
            so.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            so.setSoTimeout(readTimeout);
            OutputStream po = so.getOutputStream();
            po.write(("CONNECT " + host + ":" + hp + " HTTP/1.1\r\nHost: " + host + ":" + hp
                    + "\r\nProxy-Authorization: Basic " + auth + "\r\n\r\n").getBytes("UTF-8"));
            po.flush();
            String ph = head(so.getInputStream());
            if (!status(ph).equals("200")) throw new IOException("прокси: " + firstLine(ph));
            Socket tunnel = so;
            if (tls) {
                SSLSocket ss = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(so, host, hp, true);
                SSLParameters sp = ss.getSSLParameters();
                sp.setEndpointIdentificationAlgorithm("HTTPS");
                ss.setSSLParameters(sp);
                ss.startHandshake();
                tunnel = ss;
            }
            OutputStream os = tunnel.getOutputStream();
            os.write(("GET " + file + " HTTP/1.1\r\nHost: " + authority + "\r\n" + fields
                    + "Connection: close\r\n\r\n").getBytes("UTF-8"));
            os.flush();
            InputStream in = tunnel.getInputStream();
            String h = head(in);
            String st = status(h);
            if (st.matches("30[12378]") && header(h, "location") != null) {
                Fetch f = new Fetch(in, -1, so);
                f.location = header(h, "location");
                return f;
            }
            if (st.matches("4[0-9][0-9]")) throw new ClientError(Integer.parseInt(st));
            if (!st.equals("200")) throw new IOException(firstLine(h));
            String te = header(h, "transfer-encoding"), cl = header(h, "content-length");
            boolean chunked = te != null && te.toLowerCase(Locale.ROOT).contains("chunked");
            long len = chunked || cl == null ? -1 : Long.parseLong(cl.trim());
            Fetch result = new Fetch(chunked ? new Chunked(in) : len < 0 ? in : new Limited(in, len), len, tunnel);
            result.responseHeaders = h;
            return result;
        } catch (Exception e) {
            so.close();
            throw e;
        }
    }

    /** Reads an HTTP response head up to the blank line, byte by byte so no body is consumed. */
    static String head(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            sb.append((char) c);
            if (sb.length() > 32768) throw new IOException("слишком длинный заголовок");
            int l = sb.length();
            if (l >= 4 && sb.charAt(l - 4) == '\r' && sb.charAt(l - 3) == '\n' && sb.charAt(l - 2) == '\r' && sb.charAt(l - 1) == '\n') break;
        }
        return sb.toString();
    }

    private static String firstLine(String h) {
        int i = h.indexOf('\r');
        return i < 0 ? h : h.substring(0, i);
    }

    static String status(String h) {
        String[] p = firstLine(h).split(" ");
        return p.length > 1 ? p[1] : "";
    }

    static String header(String h, String name) {
        for (String line : h.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(name)) return line.substring(i + 1).trim();
        }
        return null;
    }

    /** Stops at Content-Length, so a kept-open connection does not hang the reader. */
    private static final class Limited extends FilterInputStream {
        private long left;

        Limited(InputStream in, long len) {
            super(in);
            left = len;
        }

        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int c = in.read();
            if (c < 0) throw new IOException("Обрыв ответа");
            left--;
            return c;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new IOException("Обрыв ответа");
            left -= n;
            return n;
        }
    }

    /** Decodes Transfer-Encoding: chunked. */
    static final class Chunked extends InputStream {
        private final InputStream in;
        private long left; // bytes left in the current chunk
        private boolean done;

        Chunked(InputStream in) { this.in = in; }

        private String line() throws IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0 && c != '\n') if (c != '\r') sb.append((char) c);
            if (c < 0 && sb.length() == 0) throw new IOException("обрыв ответа");
            return sb.toString();
        }

        private boolean next() throws IOException {
            if (done) return false;
            if (left == 0) {
                String s = line();
                if (s.isEmpty()) s = line(); // CRLF after the previous chunk
                int semi = s.indexOf(';');
                left = Long.parseLong((semi < 0 ? s : s.substring(0, semi)).trim(), 16);
                if (left == 0) {
                    done = true;
                    return false;
                }
            }
            return true;
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (!next()) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new IOException("обрыв ответа");
            left -= n;
            return n;
        }
    }
}
