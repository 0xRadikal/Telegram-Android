package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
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
            } catch (IOException expected) {
                assertEquals("not an https URL", expected.getMessage());
            }
        }
    }
}
