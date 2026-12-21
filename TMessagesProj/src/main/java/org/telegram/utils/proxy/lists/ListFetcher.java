package org.telegram.utils.proxy.lists;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.zip.GZIPInputStream;

/**
 * One HTTPS GET of a list document under SPEC §5.1: https only, manual redirects (at most 3, each https),
 * 15 s connect and read timeouts and 60 s for the whole download, conditional request, fixed User-Agent, no cookies,
 * body capped AFTER decompression. Plain java.net, so it runs unchanged on Android (HttpURLConnection) and in JVM tests.
 * Blocking: call it on a background thread; a {@link Cancel} stops it from another one.
 */
public final class ListFetcher {
    private ListFetcher() {}

    /**
     * Stops a download from another thread (REVIEW R182): the connection in use is closed, which ends a read that is
     * waiting for data. Without it, closing the add sheet only dropped the result, and the download went on, holding
     * the one download thread.
     */
    public static final class Cancel {
        private volatile boolean cancelled;
        private volatile HttpURLConnection current;

        public void cancel() {
            cancelled = true;
            closeCurrent();
        }

        public boolean isCancelled() {
            return cancelled;
        }

        void closeCurrent() {
            final HttpURLConnection c = current;
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** Opens a connection for a URL; tests point it at a local server (the URL itself stays https). */
    interface Opener {
        HttpURLConnection open(URL url) throws IOException;
    }

    static Opener opener = new Opener() {
        @Override
        public HttpURLConnection open(URL url) throws IOException {
            return (HttpURLConnection) url.openConnection();
        }
    };

    private static Timer watchdog;

    /** One daemon thread for every download's overall time limit. */
    private static synchronized Timer watchdog() {
        if (watchdog == null) {
            watchdog = new Timer("proxy-lists-download-limit", true);
        }
        return watchdog;
    }

    /** A rule of SPEC §5.1 refused the request (not https, a redirect elsewhere, too many redirects): never retried. */
    public static final class PolicyException extends IOException {
        private static final long serialVersionUID = 1L;

        public PolicyException(String message) {
            super(message);
        }
    }

    public static final class Response {
        /** HTTP status: 200 with a body, 304 unchanged, or an error status (no body read). */
        public int code;
        public byte[] body;
        public Map<String, List<String>> headers;
        public String etag;
        public String lastModified;
        /** Retry-After of an error response (429, 503), or null. */
        public String retryAfter;
        /** The URL that answered after redirects. */
        public String finalUrl;
    }

    /**
     * @param etag         stored ETag, or null
     * @param lastModified stored Last-Modified, or null
     * @throws IOException on network failure, timeout, a disallowed redirect or too many redirects
     * @throws ListDocumentParser.TooLargeException if the decoded body passes {@link Limits#MAX_BODY_BYTES}
     */
    public static Response get(String url, String etag, String lastModified)
            throws IOException, ListDocumentParser.TooLargeException {
        return get(url, etag, lastModified, null);
    }

    /** As {@link #get(String, String, String)}, stopped by {@code cancel} (may be null) from another thread. */
    public static Response get(String url, String etag, String lastModified, Cancel cancel)
            throws IOException, ListDocumentParser.TooLargeException {
        return get(url, etag, lastModified, cancel, FetchPolicy.TOTAL_TIMEOUT_MS);
    }

    /**
     * @param totalMs the whole download's limit, &gt; 0 (REVIEW R182): checked after every read, and enforced by closing
     *                the connection when a step (the TLS handshake, the status line) waits past it
     * @throws SocketTimeoutException when the limit is reached; InterruptedIOException when cancelled
     */
    public static Response get(String url, String etag, String lastModified, Cancel cancel, long totalMs)
            throws IOException, ListDocumentParser.TooLargeException {
        if (totalMs <= 0) throw new IllegalArgumentException("totalMs " + totalMs);
        String current = ProxyLink.validHttpsUrl(url);
        if (current == null) throw new PolicyException("not an https URL");
        final Cancel handle = cancel != null ? cancel : new Cancel();
        final long deadline = System.nanoTime() + totalMs * 1_000_000L;
        final boolean[] expired = {false};
        final TimerTask limit = new TimerTask() {
            @Override
            public void run() {
                expired[0] = true;
                handle.closeCurrent();
            }
        };
        watchdog().schedule(limit, totalMs);
        try {
            return getWithin(current, etag, lastModified, handle, deadline, expired, totalMs);
        } finally {
            limit.cancel();
        }
    }

    private static Response getWithin(String current, String etag, String lastModified, Cancel handle, long deadline,
                                       boolean[] expired, long totalMs) throws IOException, ListDocumentParser.TooLargeException {
        for (int redirects = 0; ; redirects++) {
            if (handle.isCancelled()) throw new InterruptedIOException("cancelled");
            if (expired[0] || System.nanoTime() - deadline > 0) throw overLimit(totalMs);
            HttpURLConnection c = opener.open(new URL(current));
            handle.current = c;
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(FetchPolicy.CONNECT_TIMEOUT_MS);
                c.setReadTimeout(FetchPolicy.READ_TIMEOUT_MS);
                c.setUseCaches(false);
                c.setRequestProperty("User-Agent", FetchPolicy.USER_AGENT);
                if (etag != null) c.setRequestProperty("If-None-Match", etag);
                if (lastModified != null) c.setRequestProperty("If-Modified-Since", lastModified);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    if (redirects >= FetchPolicy.MAX_REDIRECTS) throw new PolicyException("too many redirects");
                    String next = FetchPolicy.redirectTarget(current, c.getHeaderField("Location"));
                    if (next == null) throw new PolicyException("redirect to a non-https or invalid URL");
                    current = next;
                    continue;
                }
                Response r = new Response();
                r.code = code;
                r.finalUrl = current;
                r.headers = c.getHeaderFields();
                r.etag = c.getHeaderField("ETag");
                r.lastModified = c.getHeaderField("Last-Modified");
                r.retryAfter = c.getHeaderField("Retry-After");
                if (code == 200) {
                    InputStream in = c.getInputStream();
                    // Android's HttpURLConnection asks for gzip itself and then decodes it transparently (and drops
                    // Content-Encoding). Only a body that is still encoded is decoded here.
                    String encoding = c.getContentEncoding();
                    if (encoding != null && encoding.trim().toLowerCase(Locale.ROOT).equals("gzip")) {
                        in = new GZIPInputStream(in);
                    }
                    try {
                        r.body = readLimited(in, Limits.MAX_BODY_BYTES, deadline, totalMs, handle);
                    } finally {
                        // A cancelled or expired download's connection is disconnected already, and closing its body
                        // stream again can block: on the JDK it waits for the stream's lock, which the keep-alive
                        // cleaner holds while it reads the rest of a trickling answer (a thread dump of a unit test
                        // that hung, 2026-12-21: hours, at 10 bytes a second).
                        if (!handle.isCancelled() && !expired[0]) in.close();
                    }
                }
                // What closing the connection does to a read depends on the HTTP stack and on timing: on the JDK, probes
                // saw a read go on getting bytes, throw "stream is closed", or return -1 as if the body were complete.
                // A download that was cancelled or stopped by the limit never returns what it read: it may be part of
                // a list. This also covers an answer that arrived after a cancel (a 304, an error status).
                if (handle.isCancelled()) throw new InterruptedIOException("cancelled");
                if (expired[0]) throw overLimit(totalMs);
                return r;
            } catch (IOException e) {
                if (handle.isCancelled()) throw new InterruptedIOException("cancelled");
                if (expired[0]) throw overLimit(totalMs); // the watchdog closed the connection: say why
                throw e;
            } finally {
                handle.current = null;
                c.disconnect();
            }
        }
    }

    private static SocketTimeoutException overLimit(long totalMs) {
        return new SocketTimeoutException("no whole answer within " + (totalMs / 1000) + " s");
    }

    /** Reads the whole stream, or throws as soon as it passes {@code max} bytes (zip-bomb guard). */
    static byte[] readLimited(InputStream in, int max) throws IOException, ListDocumentParser.TooLargeException {
        return readLimited(in, max, 0, 0, null);
    }

    /**
     * As above, and after every read: InterruptedIOException once {@code cancel} is cancelled, SocketTimeoutException
     * once System.nanoTime() passes {@code deadline} (totalMs 0: no limit). Closing the connection from another thread
     * does not reliably end a read that keeps getting a few bytes (CI's JVM read a cancelled trickle on for 19 s; a probe
     * on JDK 17 went on reading in 5 runs of 5): checked here as well.
     */
    static byte[] readLimited(InputStream in, int max, long deadline, long totalMs, Cancel cancel)
            throws IOException, ListDocumentParser.TooLargeException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 64 * 1024));
        byte[] buf = new byte[16 * 1024];
        int total = 0;
        for (int n; (n = in.read(buf)) != -1; ) {
            total += n;
            if (total > max) throw new ListDocumentParser.TooLargeException(total);
            out.write(buf, 0, n);
            if (cancel != null && cancel.isCancelled()) throw new InterruptedIOException("cancelled");
            if (totalMs > 0 && System.nanoTime() - deadline > 0) throw overLimit(totalMs);
        }
        return out.toByteArray();
    }
}
