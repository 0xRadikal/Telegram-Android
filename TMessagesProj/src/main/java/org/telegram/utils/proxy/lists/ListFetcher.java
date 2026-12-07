package org.telegram.utils.proxy.lists;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * One HTTPS GET of a list document under SPEC §5.1: https only, manual redirects (at most 3, each https),
 * 15 s timeouts, conditional request, fixed User-Agent, no cookies, body capped AFTER decompression.
 * Plain java.net, so it runs unchanged on Android (HttpURLConnection) and in JVM tests. Blocking: call it
 * on a background thread.
 */
public final class ListFetcher {
    private ListFetcher() {}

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
        String current = ProxyLink.validHttpsUrl(url);
        if (current == null) throw new PolicyException("not an https URL");
        for (int redirects = 0; ; redirects++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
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
                        r.body = readLimited(in, Limits.MAX_BODY_BYTES);
                    } finally {
                        in.close();
                    }
                }
                return r;
            } finally {
                c.disconnect();
            }
        }
    }

    /** Reads the whole stream, or throws as soon as it passes {@code max} bytes (zip-bomb guard). */
    static byte[] readLimited(InputStream in, int max) throws IOException, ListDocumentParser.TooLargeException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 64 * 1024));
        byte[] buf = new byte[16 * 1024];
        int total = 0;
        for (int n; (n = in.read(buf)) != -1; ) {
            total += n;
            if (total > max) throw new ListDocumentParser.TooLargeException(total);
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
