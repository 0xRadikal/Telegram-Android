package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * REVIEW R182: a download ends at its overall limit, or at once when cancelled, however the server trickles its bytes
 * (the network lab's run 50799010192: a list sheet still loading after 274 s at 7.5 bytes/s). A local HTTP server
 * stands in for GitHub: the fetcher keeps its https URL, and the test's opener connects to the server instead.
 */
public class ListFetcherTest {
    private ServerSocket server;
    private Thread serving;
    private final java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
    private ListFetcher.Opener original;

    /** What the server does with each connection: reads the request, then runs this. */
    interface Behaviour {
        void serve(OutputStream out) throws Exception;
    }

    private void start(Behaviour behaviour) throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        serving = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    accepted.incrementAndGet();
                    s.setSoTimeout(30_000);
                    InputStream in = s.getInputStream();
                    int state = 0; // until the blank line ending the request
                    while (state < 4) {
                        int b = in.read();
                        if (b < 0) break;
                        state = (b == '\r' && (state == 0 || state == 2)) || (b == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
                    }
                    behaviour.serve(s.getOutputStream());
                } catch (Exception ignore) {
                    // the client went away: that is what most tests do
                }
            }
        });
        serving.setDaemon(true);
        serving.start();
        final int port = server.getLocalPort();
        original = ListFetcher.opener;
        ListFetcher.opener = new ListFetcher.Opener() {
            @Override
            public HttpURLConnection open(URL url) throws IOException {
                return (HttpURLConnection) new URL("http://127.0.0.1:" + port + url.getPath()).openConnection();
            }
        };
    }

    @Before
    public void none() {
        original = null;
    }

    @After
    public void stop() throws IOException {
        if (original != null) ListFetcher.opener = original;
        synchronized (stubborn) {
            for (Stubborn s : stubborn) s.reallyDisconnect();
            stubborn.clear();
        }
        if (server != null) server.close();
    }

    private static void trickle(OutputStream out, byte[] bytes, long everyMs) throws Exception {
        for (byte b : bytes) {
            out.write(b);
            out.flush();
            Thread.sleep(everyMs);
        }
    }

    /**
     * The head of every trickling answer. Connection: close, or the JDK keeps the connection alive, and a disconnect()
     * hands the stream to its keep-alive cleaner, which then holds the stream's lock while it reads the rest of the
     * trickle: a close() behind it waited until JUnit's 20 s timeout (a thread dump, 2026-12-21; under load, 2 runs in a
     * few dozen). Android's HttpURLConnection has no such cleaner; aCancelledDownloadNeverWaitsForItsStreamToClose
     * covers a stack whose close() blocks.
     */
    private static final byte[] TRICKLE_HEAD =
            "HTTP/1.1 200 OK\r\nContent-Length: 100000\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /** A body of 100,000 bytes, a byte every 100 ms: each read gets data long before the 15 s read timeout. */
    private void startTrickle() throws IOException {
        start(out -> {
            out.write(TRICKLE_HEAD);
            out.flush();
            trickle(out, new byte[100000], 100);
        });
    }

    private static ListFetcher.Cancel cancelIn(long ms) {
        final ListFetcher.Cancel cancel = new ListFetcher.Cancel();
        final Thread t = new Thread(() -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignore) {
            }
            cancel.cancel();
        });
        t.setDaemon(true);
        t.start();
        return cancel;
    }

    private final List<Stubborn> stubborn = new ArrayList<>();

    /** From now on the fetcher gets connections whose disconnect() behaves as {@code mode} says. */
    private void wrap(Stubborn.Mode mode) {
        final ListFetcher.Opener local = ListFetcher.opener;
        ListFetcher.opener = new ListFetcher.Opener() {
            @Override
            public HttpURLConnection open(URL url) throws IOException {
                final Stubborn s = new Stubborn(local.open(url), mode);
                synchronized (stubborn) {
                    stubborn.add(s);
                }
                return s;
            }
        };
    }

    /**
     * An HTTP stack whose disconnect() does not end a read in progress: KEEPS_READING, the read goes on getting bytes;
     * ENDS_AS_EOF, the read in progress and every later one return -1, a normal end of the body; CLOSE_BLOCKS, reads go
     * on and, once disconnected, the body stream's close() waits 30 s (the JDK's, behind its keep-alive cleaner). The
     * real connection is closed only by the test's cleanup.
     */
    static final class Stubborn extends HttpURLConnection {
        enum Mode { KEEPS_READING, ENDS_AS_EOF, CLOSE_BLOCKS }

        private final HttpURLConnection real;
        private final Mode mode;
        private volatile boolean disconnected;

        Stubborn(HttpURLConnection real, Mode mode) {
            super(real.getURL());
            this.real = real;
            this.mode = mode;
        }

        @Override public void setInstanceFollowRedirects(boolean follow) { real.setInstanceFollowRedirects(follow); }
        @Override public void setConnectTimeout(int ms) { real.setConnectTimeout(ms); }
        @Override public void setReadTimeout(int ms) { real.setReadTimeout(ms); }
        @Override public void setUseCaches(boolean use) { real.setUseCaches(use); }
        @Override public void setRequestProperty(String key, String value) { real.setRequestProperty(key, value); }
        @Override public void connect() throws IOException { real.connect(); }
        @Override public boolean usingProxy() { return false; }
        @Override public int getResponseCode() throws IOException { return real.getResponseCode(); }
        @Override public String getHeaderField(String name) { return real.getHeaderField(name); }
        @Override public Map<String, List<String>> getHeaderFields() { return real.getHeaderFields(); }
        @Override public String getContentEncoding() { return real.getContentEncoding(); }

        @Override
        public InputStream getInputStream() throws IOException {
            return new FilterInputStream(real.getInputStream()) {
                @Override
                public int read() throws IOException {
                    final int b = super.read();
                    return disconnected && mode == Mode.ENDS_AS_EOF ? -1 : b;
                }

                @Override
                public int read(byte[] buf, int off, int len) throws IOException {
                    final int n = super.read(buf, off, len);
                    return disconnected && mode == Mode.ENDS_AS_EOF ? -1 : n;
                }

                @Override
                public void close() throws IOException {
                    if (disconnected && mode == Mode.CLOSE_BLOCKS) {
                        try {
                            Thread.sleep(30_000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    super.close();
                }
            };
        }

        @Override
        public void disconnect() {
            disconnected = true;
        }

        void reallyDisconnect() {
            real.disconnect();
        }
    }

    @Test(timeout = 20_000)
    public void aBodyThatTricklesEndsAtTheOverallLimit() throws Exception {
        start(out -> {
            out.write(TRICKLE_HEAD);
            out.flush();
            trickle(out, new byte[100000], 100);  // a byte every 100 ms: each read gets data long before 15 s
        });
        long t0 = System.nanoTime();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, null, 1500);
            fail("a trickle must not be read to its end");
        } catch (SocketTimeoutException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue("ended at the limit, not much later: " + ms + " ms", ms >= 1400 && ms < 4000);
            assertEquals(FetchPolicy.NetworkKind.TIMEOUT, FetchPolicy.classify(e));
        }
    }

    @Test(timeout = 20_000)
    public void aStatusLineThatTricklesEndsAtTheOverallLimit() throws Exception {
        // The headers never complete: the fetcher waits in getResponseCode(), where only closing the connection helps.
        start(out -> trickle(out, "HTTP/1.1 200 OK\r\nX-Slow: ".concat(new String(new char[400]).replace('\0', 'x')).getBytes(StandardCharsets.US_ASCII), 100));
        long t0 = System.nanoTime();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, null, 1500);
            fail("headers that never end must not be waited for");
        } catch (SocketTimeoutException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue("ended at the limit, not much later: " + ms + " ms", ms >= 1400 && ms < 4000);
        }
    }

    @Test(timeout = 20_000)
    public void cancelEndsADownloadAtOnce() throws Exception {
        start(out -> {
            out.write(TRICKLE_HEAD);
            out.flush();
            trickle(out, new byte[100000], 100);
        });
        final ListFetcher.Cancel cancel = new ListFetcher.Cancel();
        new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignore) {
            }
            cancel.cancel();
        }).start();
        long t0 = System.nanoTime();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, cancel, 60_000);
            fail("a cancelled download must not go on");
        } catch (InterruptedIOException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue("ended at the cancel: " + ms + " ms", ms < 3000);
            assertTrue(cancel.isCancelled());
            assertTrue("a cancel is not a time-out", !(e instanceof SocketTimeoutException));
        }
    }

    @Test(timeout = 20_000)
    public void cancelEndsAWaitForTheStatusLine() throws Exception {
        // The server says nothing at all: no read returns, so only closing the connection ends the wait (else 15 s).
        start(out -> Thread.sleep(20_000));
        final ListFetcher.Cancel cancel = cancelIn(500);
        long t0 = System.nanoTime();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, cancel, 60_000);
            fail("a cancelled download must not go on");
        } catch (InterruptedIOException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue("ended at the cancel: " + ms + " ms", ms < 3000);
            assertTrue("a cancel is not a time-out", !(e instanceof SocketTimeoutException));
        }
    }

    @Test(timeout = 20_000)
    public void cancelEndsATrickleWhereClosingDoesNotStopTheRead() throws Exception {
        // As on CI's JVM (build 50801964748): the connection's disconnect() does not end a read that keeps getting bytes.
        startTrickle();
        wrap(Stubborn.Mode.KEEPS_READING);
        final ListFetcher.Cancel cancel = cancelIn(500);
        long t0 = System.nanoTime();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, cancel, 60_000);
            fail("a cancelled download must not go on");
        } catch (InterruptedIOException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue("ended at the cancel: " + ms + " ms", ms < 3000);
        }
    }

    @Test(timeout = 20_000)
    public void aCancelledDownloadNeverReturnsPartOfTheList() throws Exception {
        // A stack where the closed connection reads as a normal end: the part read so far is not a list.
        startTrickle();
        wrap(Stubborn.Mode.ENDS_AS_EOF);
        final ListFetcher.Cancel cancel = cancelIn(500);
        try {
            ListFetcher.Response r = ListFetcher.get("https://lists.example/a.txt", null, null, cancel, 60_000);
            fail("returned " + (r.body == null ? "no body" : r.body.length + " bytes") + " of a cancelled download");
        } catch (InterruptedIOException e) {
            assertTrue("a cancel is not a time-out", !(e instanceof SocketTimeoutException));
        }
    }

    @Test(timeout = 20_000)
    public void aDownloadOverTheLimitNeverReturnsPartOfTheList() throws Exception {
        startTrickle();
        wrap(Stubborn.Mode.ENDS_AS_EOF);
        try {
            ListFetcher.Response r = ListFetcher.get("https://lists.example/a.txt", null, null, null, 1500);
            fail("returned " + (r.body == null ? "no body" : r.body.length + " bytes") + " of a download over its limit");
        } catch (SocketTimeoutException e) {
            assertEquals(FetchPolicy.NetworkKind.TIMEOUT, FetchPolicy.classify(e));
        }
    }

    @Test(timeout = 20_000)
    public void aCancelledDownloadNeverWaitsForItsStreamToClose() throws Exception {
        startTrickle();
        wrap(Stubborn.Mode.CLOSE_BLOCKS);
        final ListFetcher.Cancel cancel = cancelIn(500);
        long t0 = System.nanoTime();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, cancel, 60_000);
            fail("a cancelled download must not go on");
        } catch (InterruptedIOException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue("ended at the cancel, not after its stream's close: " + ms + " ms", ms < 3000);
        }
    }

    @Test(timeout = 20_000)
    public void aDownloadOverTheLimitNeverWaitsForItsStreamToClose() throws Exception {
        startTrickle();
        wrap(Stubborn.Mode.CLOSE_BLOCKS);
        long t0 = System.nanoTime();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, null, 1500);
            fail("a download over its limit must not go on");
        } catch (SocketTimeoutException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue("ended at the limit, not after its stream's close: " + ms + " ms", ms < 4000);
        }
    }

    @Test(timeout = 20_000)
    public void aCancelBeforeTheStartOpensNothing() throws Exception {
        start(out -> { });
        ListFetcher.Cancel cancel = new ListFetcher.Cancel();
        cancel.cancel();
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, cancel, 60_000);
            fail("cancelled before it started");
        } catch (InterruptedIOException e) {
            assertTrue(!(e instanceof SocketTimeoutException));
        }
        Thread.sleep(300);
        assertEquals("no connection was opened", 0, accepted.get());
    }

    @Test(timeout = 20_000)
    public void aLimitOfNothingIsRefused() throws Exception {
        start(out -> { });
        try {
            ListFetcher.get("https://lists.example/a.txt", null, null, null, 0);
            fail("no time at all is not a limit");
        } catch (IllegalArgumentException expected) {
        }
        Thread.sleep(300);
        assertEquals("no connection was opened", 0, accepted.get());
    }

    @Test(timeout = 20_000)
    public void aNormalDownloadIsUnchanged() throws Exception {
        final byte[] body = "tg://proxy?server=a.example&port=443&secret=dd00000000000000000000000000000000\n".getBytes(StandardCharsets.US_ASCII);
        start(out -> {
            out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nETag: \"v1\"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        });
        ListFetcher.Response r = ListFetcher.get("https://lists.example/a.txt", null, null);
        assertEquals(200, r.code);
        assertArrayEquals(body, r.body);
        assertEquals("\"v1\"", r.etag);
        assertEquals("https://lists.example/a.txt", r.finalUrl);
    }

    @Test(timeout = 20_000)
    public void aSlowButSteadyDownloadWithinTheLimitCompletes() throws Exception {
        final byte[] body = new byte[20];
        start(out -> {
            out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            trickle(out, body, 50);  // 1 s in all, under a 5 s limit
        });
        ListFetcher.Response r = ListFetcher.get("https://lists.example/a.txt", null, null, null, 5000);
        assertEquals(200, r.code);
        assertEquals(20, r.body.length);
    }
}
