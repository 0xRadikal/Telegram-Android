package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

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
        if (server != null) server.close();
    }

    private static void trickle(OutputStream out, byte[] bytes, long everyMs) throws Exception {
        for (byte b : bytes) {
            out.write(b);
            out.flush();
            Thread.sleep(everyMs);
        }
    }

    @Test(timeout = 20_000)
    public void aBodyThatTricklesEndsAtTheOverallLimit() throws Exception {
        start(out -> {
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
