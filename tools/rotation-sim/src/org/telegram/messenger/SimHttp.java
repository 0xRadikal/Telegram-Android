package org.telegram.messenger;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
/**
 * Serves list downloads in the simulator: every https URL is answered from bodies (200), else 404. Nothing reaches
 * the network. The real ListFetcher runs on top (redirects, headers, size limits). A URL may have an ETag (a request
 * whose If-None-Match has it gets 304, as GitHub answers) or a status that overrides everything (a 503), and its host may
 * be slow. While the network is down, nothing answers.
 */
public final class SimHttp {
    public static final Map<String, String> bodies = new HashMap<>();
    public static final List<String> requested = new ArrayList<>();
    public static final Map<String, String> etags = new HashMap<>();
    public static final Map<String, Integer> status = new HashMap<>();
    public static final Map<String, Long> slowMs = new HashMap<>();
    public static boolean down;
    private static boolean installed;

    public static void serve(String url, String body) {
        if (!installed) {
            URL.setURLStreamHandlerFactory(protocol -> "https".equals(protocol) ? new URLStreamHandler() {
                @Override protected URLConnection openConnection(URL u) { return new Conn(u); }
            } : null);
            installed = true;
        }
        DispatchQueue.run = true;
        bodies.put(url, body);
    }

    private static final class Conn extends HttpURLConnection {
        private final String body;
        private final String etag;
        private final Integer forced;
        private long takesMs;
        Conn(URL u) {
            super(u);
            requested.add(u.toString());
            body = bodies.get(u.toString());
            etag = etags.get(u.toString());
            forced = status.get(u.toString());
            takesMs = slowMs.getOrDefault(u.toString(), 0L);
        }
        @Override public void connect() throws IOException {
            AndroidUtilities.taskTookMs += takesMs;
            takesMs = 0;
            if (down) throw new java.net.SocketTimeoutException("connect timed out");
        }
        @Override public void disconnect() { }
        @Override public boolean usingProxy() { return false; }
        @Override public int getResponseCode() throws IOException {
            connect();
            if (forced != null) return forced;
            if (body == null) return 404;
            return etag != null && etag.equals(getRequestProperty("If-None-Match")) ? 304 : 200;
        }
        @Override public String getHeaderField(String name) { return "ETag".equalsIgnoreCase(name) ? etag : null; }
        @Override public Map<String, List<String>> getHeaderFields() { return new HashMap<>(); }
        @Override public InputStream getInputStream() throws IOException {
            if (body == null) throw new IOException("404");
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
    }
}
