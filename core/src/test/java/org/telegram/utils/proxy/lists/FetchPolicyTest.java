package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.junit.Test;

public class FetchPolicyTest {

    private static final long M = 60_000L, H = 60 * M;

    @Test public void redirectsStayHttpsWithoutUserinfo() {
        String base = "https://raw.example.com/o/r/main/list.txt";
        assertEquals("https://raw.example.com/o/r/main/other.txt", FetchPolicy.redirectTarget(base, "other.txt"));
        assertEquals("https://raw.example.com/x?y=1", FetchPolicy.redirectTarget(base, "/x?y=1"));
        assertEquals("https://cdn.example.net/l.txt", FetchPolicy.redirectTarget(base, "https://cdn.example.net/l.txt"));
        assertEquals("https://cdn.example.net/l.txt", FetchPolicy.redirectTarget(base, "//cdn.example.net/l.txt"));
        assertNull(FetchPolicy.redirectTarget(base, "http://cdn.example.net/l.txt"));       // downgrade
        assertNull(FetchPolicy.redirectTarget(base, "https://u:p@cdn.example.net/l.txt"));  // credentials
        assertNull(FetchPolicy.redirectTarget(base, "ftp://cdn.example.net/l.txt"));
        assertNull(FetchPolicy.redirectTarget(base, "https://bad host/l.txt"));
        assertNull(FetchPolicy.redirectTarget(base, ""));
        assertNull(FetchPolicy.redirectTarget(base, null));
    }

    @Test public void backoffSteps() {
        assertEquals(0, FetchPolicy.backoffMs(0));
        assertEquals(15 * M, FetchPolicy.backoffMs(1));
        assertEquals(H, FetchPolicy.backoffMs(2));
        assertEquals(6 * H, FetchPolicy.backoffMs(3));
        assertEquals(6 * H, FetchPolicy.backoffMs(50));
    }

    @Test public void intervalPrecedenceAndClamp() {
        assertEquals(2, FetchPolicy.intervalHours(2, 1));            // the user's choice wins
        assertEquals(1, FetchPolicy.intervalHours(0, 1));            // then the list's meta
        assertEquals(6, FetchPolicy.intervalHours(0, 0));            // then the default
        assertEquals(168, FetchPolicy.intervalHours(9999, 0));
    }

    @Test public void intervalInMinutes() {
        assertEquals(360, FetchPolicy.intervalMinutes(0, 0, 0));      // nothing set: 6 hours
        assertEquals(720, FetchPolicy.intervalMinutes(0, 0, 12));     // the list's own interval
        assertEquals(120, FetchPolicy.intervalMinutes(0, 2, 12));     // the older hour-based choice
        assertEquals(30, FetchPolicy.intervalMinutes(30, 2, 12));     // the user's minutes win
        assertEquals(15, FetchPolicy.intervalMinutes(5, 0, 0));       // at least 15 minutes
        assertEquals(168 * 60, FetchPolicy.intervalMinutes(99_999, 0, 0));
    }

    @Test public void dueScheduleInMinutes() {
        long now = 1_796_515_200_000L;
        assertFalse(FetchPolicy.isDueMinutes(now, now - 14 * M, now - 14 * M, 0, 15, 0));
        assertTrue(FetchPolicy.isDueMinutes(now, now - 15 * M, now - 15 * M, 0, 15, 0));
        assertEquals(now - 14 * M + 15 * M, FetchPolicy.nextDueAtMinutes(now - 14 * M, now - 14 * M, 0, 15, 0));
        // The hour-based form is the same rule.
        assertEquals(FetchPolicy.nextDueAt(now - 5 * H, now - 5 * H, 0, 6, 0), FetchPolicy.nextDueAtMinutes(now - 5 * H, now - 5 * H, 0, 360, 0));
        // Failures still back off from the last attempt, whatever the interval.
        assertFalse(FetchPolicy.isDueMinutes(now, now - 20 * M, now - 10 * M, 1, 15, 0));
    }

    @Test public void dueSchedule() {
        long now = 1_796_515_200_000L;
        assertTrue(FetchPolicy.isDue(now, 0, 0, 0, 6));                          // never updated
        assertFalse(FetchPolicy.isDue(now, now - 5 * H, now - 5 * H, 0, 6));
        assertTrue(FetchPolicy.isDue(now, now - 6 * H, now - 6 * H, 0, 6));
        assertTrue(FetchPolicy.isDue(now, now + 3 * H, now + 3 * H, 0, 6));      // clock moved back: due
        // After failures the backoff counts from the last attempt, not from the last success.
        assertFalse(FetchPolicy.isDue(now, now - 7 * H, now - 10 * M, 1, 6));
        assertTrue(FetchPolicy.isDue(now, now - 7 * H, now - 15 * M, 1, 6));
        assertFalse(FetchPolicy.isDue(now, now - 7 * H, now - 59 * M, 2, 6));
        assertTrue(FetchPolicy.isDue(now, now - 7 * H, now + M, 2, 6));          // attempt "in the future": due
        assertEquals(now - 5 * H + 6 * H, FetchPolicy.nextDueAt(now - 5 * H, now - 5 * H, 0, 6));
        assertEquals(0, FetchPolicy.nextDueAt(0, 0, 0, 6));
    }

    @Test public void mirrorsOnlyForNetworkFailuresAnd5xxOnOpenLists() {
        assertTrue(FetchPolicy.mayTryMirror(false, -1, 1));
        assertTrue(FetchPolicy.mayTryMirror(false, 503, 2));
        assertFalse(FetchPolicy.mayTryMirror(false, 404, 1));
        assertFalse(FetchPolicy.mayTryMirror(false, 200, 1));
        assertFalse(FetchPolicy.mayTryMirror(true, -1, 1));                      // personal lists: never
        assertFalse(FetchPolicy.mayTryMirror(false, -1, 0));
    }

    @Test public void mirrorContentMustDeclareTheSameChannel() {
        assertTrue(FetchPolicy.mirrorContentAccepted(null, null));               // "no channel" is a value too
        assertFalse(FetchPolicy.mirrorContentAccepted(null, "Raydikalx"));
        assertFalse(FetchPolicy.mirrorContentAccepted("Raydikalx", null));
        assertTrue(FetchPolicy.mirrorContentAccepted("Raydikalx", "raydikalx"));
        assertFalse(FetchPolicy.mirrorContentAccepted("Raydikalx", "Other"));
    }

    @Test public void httpFailures() {
        assertEquals(FetchPolicy.Failure.ACCESS_ENDED, FetchPolicy.failureForHttp(403, true));
        assertEquals(FetchPolicy.Failure.ACCESS_ENDED, FetchPolicy.failureForHttp(410, true));
        assertEquals(FetchPolicy.Failure.HTTP, FetchPolicy.failureForHttp(403, false));
        assertEquals(FetchPolicy.Failure.HTTP, FetchPolicy.failureForHttp(500, true));
    }

    @Test public void bodyLimitIsExact() throws Exception {
        assertEquals(10, ListFetcher.readLimited(new ByteArrayInputStream(new byte[10]), 10).length);
        assertEquals(0, ListFetcher.readLimited(new ByteArrayInputStream(new byte[0]), 10).length);
        try {
            ListFetcher.readLimited(new ByteArrayInputStream(new byte[11]), 10);
            fail();
        } catch (ListDocumentParser.TooLargeException expected) {
            // ok
        }
    }

    @Test public void onlyHttpsIsFetched() throws Exception {
        for (String url : new String[] {"http://example.com/l.txt", "https://u:p@example.com/l.txt", "file:///etc/hosts"}) {
            try {
                ListFetcher.get(url, null, null);
                fail(url);
            } catch (ListFetcher.PolicyException expected) {
                assertEquals("not an https URL", expected.getMessage());
                assertEquals(FetchPolicy.NetworkKind.REDIRECT, FetchPolicy.classify(expected));
            }
        }
    }

    @Test public void networkFailuresAreToldApart() {
        assertEquals(FetchPolicy.NetworkKind.TIMEOUT, FetchPolicy.classify(new SocketTimeoutException("read timed out")));
        assertEquals(FetchPolicy.NetworkKind.DNS, FetchPolicy.classify(new UnknownHostException("raw.githubusercontent.com")));
        assertEquals(FetchPolicy.NetworkKind.TLS, FetchPolicy.classify(new SSLHandshakeException("handshake")));
        assertEquals(FetchPolicy.NetworkKind.TLS, FetchPolicy.classify(new SSLPeerUnverifiedException("peer")));
        assertEquals(FetchPolicy.NetworkKind.CONNECT, FetchPolicy.classify(new ConnectException("refused")));
        assertEquals(FetchPolicy.NetworkKind.CONNECT, FetchPolicy.classify(new NoRouteToHostException("no route")));
        assertEquals(FetchPolicy.NetworkKind.RESET, FetchPolicy.classify(new SocketException("Connection reset")));
        assertEquals(FetchPolicy.NetworkKind.RESET, FetchPolicy.classify(new EOFException()));
        assertEquals(FetchPolicy.NetworkKind.OTHER, FetchPolicy.classify(new IOException("other")));
        assertEquals(FetchPolicy.NetworkKind.REDIRECT, FetchPolicy.classify(new ListFetcher.PolicyException("too many redirects")));
    }

    @Test public void retryAfterBothForms() {
        long now = 1_796_576_400_000L;                                         // Sun, 06 Dec 2026 17:00:00 GMT (Python)
        assertEquals(120_000, FetchPolicy.retryAfterMs("120", now));
        assertEquals(0, FetchPolicy.retryAfterMs("0", now));
        assertEquals(5_000, FetchPolicy.retryAfterMs(" 5 ", now));
        assertEquals(24 * 3_600_000L, FetchPolicy.retryAfterMs("9999999999", now));  // capped at a day
        assertEquals(30_000, FetchPolicy.retryAfterMs("Sun, 06 Dec 2026 17:00:30 GMT", now));
        assertEquals(0, FetchPolicy.retryAfterMs("Sun, 06 Dec 2026 16:59:00 GMT", now)); // already passed
        assertEquals(-1, FetchPolicy.retryAfterMs("-5", now));
        assertEquals(-1, FetchPolicy.retryAfterMs("soon", now));
        assertEquals(-1, FetchPolicy.retryAfterMs("", now));
        assertEquals(-1, FetchPolicy.retryAfterMs(null, now));
    }

    @Test public void quickRetriesOnlyWhereTheyHelp() {
        FetchPolicy.NetworkKind t = FetchPolicy.NetworkKind.TIMEOUT;
        assertEquals(2_000, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.NETWORK, t, -1, -1));
        assertEquals(5_000, FetchPolicy.quickRetryDelayMs(1, FetchPolicy.Failure.NETWORK, t, -1, -1));
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(2, FetchPolicy.Failure.NETWORK, t, -1, -1));     // two retries at most
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.NETWORK, FetchPolicy.NetworkKind.REDIRECT, -1, -1));
        assertEquals(2_000, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 503, -1));
        assertEquals(8_000, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 503, 8_000));
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 503, 60_000));
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 429, -1));    // no wait given
        assertEquals(3_000, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 429, 3_000));
        assertEquals(1_000, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 429, 0));
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 429, 11_000));
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.HTTP, null, 404, -1));
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.TOO_LARGE, null, 200, -1));
        assertEquals(-1, FetchPolicy.quickRetryDelayMs(0, FetchPolicy.Failure.NOT_A_LIST, null, 200, -1));
    }

    @Test public void backgroundRefreshWaitsForRetryAfter() {
        long now = 1_796_515_200_000L;
        // Failed once 20 min ago (backoff 15 min: due), but the server asked for 1 h: not due until then.
        assertFalse(FetchPolicy.isDue(now, now - 7 * H, now - 20 * M, 1, 6, now + 40 * M));
        assertTrue(FetchPolicy.isDue(now, now - 7 * H, now - 20 * M, 1, 6, now - 1));
        assertEquals(now + 40 * M, FetchPolicy.nextDueAt(now - 7 * H, now - 20 * M, 1, 6, now + 40 * M));
        // A request more than a day past the normal time is not trusted (a broken header or clock).
        assertTrue(FetchPolicy.isDue(now, now - 7 * H, now - 20 * M, 1, 6, now + 3 * 24 * H));
    }

    @Test public void onlyAListOfSomeSizeThatCameAtOnceProvesTheLink() {
        // REVIEW R189: 8 KB in 1.5 s. The live 100-proxy list has 9,464 bytes (2026-12-21).
        assertTrue(FetchPolicy.cameQuickly(200, 9_464, 400));
        assertTrue(FetchPolicy.cameQuickly(200, 8 * 1024, 1_500));
        assertTrue(!FetchPolicy.cameQuickly(200, 8 * 1024 - 1, 100));  // two packets come quickly on any link
        assertTrue(!FetchPolicy.cameQuickly(200, 9_464, 1_501));
        assertTrue(!FetchPolicy.cameQuickly(304, 9_464, 100));
        assertTrue(!FetchPolicy.cameQuickly(503, 9_464, 100));
    }

    @Test public void aUserStartedDownloadsAttemptsShareOneMinute() {
        // REVIEW R183: three attempts of a minute each kept a sheet on a throttled link loading for three minutes.
        assertEquals(60_000, FetchPolicy.attemptLimitMs(0));
        assertEquals(60_000, FetchPolicy.attemptLimitMs(-5));          // a clock that went back counts as none spent
        assertEquals(11_000, FetchPolicy.attemptLimitMs(47_000 + 2_000)); // run 7: an attempt ended at 47 s, a 2 s wait
        assertEquals(10_000, FetchPolicy.attemptLimitMs(50_000));      // exactly the least worth an attempt
        assertEquals(-1, FetchPolicy.attemptLimitMs(50_001));
        assertEquals(-1, FetchPolicy.attemptLimitMs(60_000));
        assertEquals(-1, FetchPolicy.attemptLimitMs(3_600_000));
    }

    @Test public void aWholeDownloadIsLimitedToAMinute() {
        // REVIEW R182: the per-read timeouts never end a trickle; one download, redirects included, gets a minute.
        assertEquals(60_000, FetchPolicy.TOTAL_TIMEOUT_MS);
        assertTrue(FetchPolicy.TOTAL_TIMEOUT_MS > FetchPolicy.READ_TIMEOUT_MS + FetchPolicy.CONNECT_TIMEOUT_MS);
    }

    // REVIEW R195: every proxy of a list was blocked, and its next update was hours away while its source had new ones.
    @Test public void aListThatHasStoppedWorkingIsUpdatedBeforeItsTime() {
        long now = 1_800_000_000_000L;
        assertTrue(FetchPolicy.isEarlyDue(now, now - 15 * M, now - 15 * M, 0));
        assertFalse("its content is young", FetchPolicy.isEarlyDue(now, now - 15 * M + 1, now - 3 * H, 0));
        assertFalse("that is hours before its time", FetchPolicy.isDueMinutes(now, now - 15 * M, now - 15 * M, 0, 360, 0));
        assertTrue("never updated, never tried", FetchPolicy.isEarlyDue(now, 0, 0, 0));
        assertTrue("the last attempt failed 3 minutes ago", FetchPolicy.isEarlyDue(now, now - 3 * H, now - 3 * M, 0));
        assertFalse("a moment ago", FetchPolicy.isEarlyDue(now, now - 3 * H, now - 3 * M + 1, 0));
        assertTrue("a clock that moved back", FetchPolicy.isEarlyDue(now, now + H, now + H, 0));
    }

    @Test public void anEarlyUpdateWaitsForTheServersTimeToo() {
        long now = 1_800_000_000_000L;
        assertFalse(FetchPolicy.isEarlyDue(now, now - 3 * H, now - H, now + 1));
        assertTrue("that time has come", FetchPolicy.isEarlyDue(now, now - 3 * H, now - H, now));
        assertFalse(FetchPolicy.isEarlyDue(now, now - 3 * H, now - H, now + 24 * H));
        assertTrue("over a day away is not trusted, as for the updates on time", FetchPolicy.isEarlyDue(now, now - 3 * H, now - H, now + 24 * H + 1));
    }
}
