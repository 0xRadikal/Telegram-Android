package org.telegram.utils.network;

import android.net.Uri;
import android.webkit.WebResourceResponse;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/**
 * telegram-web-app.js, which every mini app loads before anything else (REVIEW R237).
 * <p>
 * No WebView goes through a proxy. Where Telegram is blocked telegram.org is, too, and the page waits for its script until the connection
 * is given up, or goes on without it and does not work, also if the mini app's own site is open. Other sites of Telegram's have the same
 * file: of eight Iranian networks (December 2026) none let telegram.org through, five telega.one, and all of them fragment.com. So while a
 * proxy is in use the app gets it from whichever answers, and keeps it for the 4 days that the server allows.
 */
public final class WebAppScript {
    private static final String HOST = "telegram.org", PATH = "/js/telegram-web-app.js";
    private static final long KEEP_MS = 4 * 24 * 3600_000L;
    private static final int NEXT_MS = 1_500, HOST_MS = 5_000, LIMIT_MS = 10_000;
    private static final int MAX_SIZE = 2 * 1024 * 1024;

    private static FileMirror mirror;

    private WebAppScript() {
    }

    /** @return the script, if it is what the page asks for and a proxy is in use; null: the WebView loads it as ever */
    public static WebResourceResponse intercept(Uri url) {
        if (url == null || !HOST.equals(url.getHost()) || !PATH.equals(url.getPath()) || !"https".equals(url.getScheme()) || !SharedConfig.isProxyEnabled()) {
            return null;
        }
        final int version = Utilities.parseInt(url.getQuery());
        final FutureTask<byte[]> file = new FutureTask<>((Callable<byte[]>) () -> mirror().get(version, System.currentTimeMillis()));
        new Thread(file, "WebAppScript").start(); // the WebView asks for one thing after another: it must not wait here
        return new WebResourceResponse("application/javascript", "utf-8", 200, "OK", Collections.singletonMap("Access-Control-Allow-Origin", "*"), new Later(file));
    }

    private static synchronized FileMirror mirror() {
        if (mirror == null) {
            mirror = new FileMirror(new String[]{HOST, "fragment.com", "telega.one"}, WebAppScript::download,
                    new File(ApplicationLoader.applicationContext.getCacheDir(), "webapp/telegram-web-app.js"), KEEP_MS, NEXT_MS, LIMIT_MS);
        }
        return mirror;
    }

    private static byte[] download(String host) throws IOException {
        final HttpURLConnection connection = (HttpURLConnection) new URL("https://" + host + PATH).openConnection();
        try {
            connection.setConnectTimeout(HOST_MS);
            connection.setReadTimeout(HOST_MS);
            connection.setInstanceFollowRedirects(false);
            if (connection.getResponseCode() != 200) {
                return null;
            }
            final ByteArrayOutputStream out = new ByteArrayOutputStream(160 * 1024);
            final byte[] buffer = new byte[16 * 1024];
            final InputStream in = connection.getInputStream();
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_SIZE) {
                    return null;
                }
            }
            FileLog.d("mini app script: " + out.size() + " bytes from " + host);
            return out.toString("UTF-8").contains("Telegram.WebApp") ? out.toByteArray() : null;
        } catch (IOException e) {
            FileLog.d("mini app script: " + host + ": " + e);
            throw e;
        } finally {
            connection.disconnect();
        }
    }

    /** What the WebView reads on a thread of its own, as soon as it is there. */
    private static final class Later extends InputStream {
        private final FutureTask<byte[]> file;
        private InputStream in;

        Later(FutureTask<byte[]> file) {
            this.file = file;
        }

        private InputStream in() throws IOException {
            if (in == null) {
                final byte[] bytes;
                try {
                    bytes = file.get();
                } catch (Exception e) {
                    throw new IOException(e);
                }
                if (bytes == null) {
                    throw new IOException("no host has the script");
                }
                in = new ByteArrayInputStream(bytes);
            }
            return in;
        }

        @Override
        public int read() throws IOException {
            return in().read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return in().read(b, off, len);
        }

        @Override
        public long skip(long n) throws IOException {
            return in().skip(n);
        }

        @Override
        public int available() throws IOException {
            return in().available();
        }
    }
}
