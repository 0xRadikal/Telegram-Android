package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class AddressRaceTest {

    private static final long N = AddressRace.NEXT_MS, LIMIT = 10_000, GRACE = 14_000, LAST = AddressRace.LEAST_MS + GRACE;
    private static final List<String> NONE = Collections.emptyList();

    private static List<String> l(String... s) {
        return Arrays.asList(s);
    }

    @Test public void oneAfterTheOtherWhileNobodyAnswers() {
        AddressRace r = new AddressRace(l("a", "b", "c"), false, N, LIMIT, GRACE, 100);
        assertEquals(l("a"), r.start(100));
        assertEquals(NONE, r.start(100));
        assertEquals(100 + N, r.lookAgainAt());
        assertEquals(NONE, r.start(100 + N - 1));
        assertEquals(l("b"), r.start(100 + N));
        assertEquals(l("c"), r.start(100 + 2 * N));
        assertEquals("all are asked: only the end is left", 100 + LIMIT + LAST, r.lookAgainAt());
        assertEquals(NONE, r.start(100 + 3 * N));
        assertFalse("each ends by itself", r.isLost(100 + LIMIT + LAST - 1));
        assertTrue("and if one never does, the race does", r.isLost(100 + LIMIT + LAST));
    }

    @Test public void aFailureIsNotWaitedFor() {
        AddressRace r = new AddressRace(l("a", "b"), false, N, LIMIT, GRACE, 0);
        r.start(0);
        r.failed("a");
        assertTrue(r.lookAgainAt() <= 10);
        assertFalse(r.isLost(10));
        assertEquals(l("b"), r.start(10));
        r.failed("b");
        assertTrue("nobody is left", r.isLost(20));
    }

    @Test public void theFailureOfOneDoesNotEndTheOthers() {
        AddressRace r = new AddressRace(l("a", "b"), false, N, LIMIT, GRACE, 0);
        r.start(0);
        r.start(N);
        r.failed("a");
        assertFalse(r.isLost(N + 1));
        r.failed("a"); // told twice
        r.failed("unknown");
        assertFalse(r.isLost(N + 2));
        r.failed("b");
        assertTrue(r.isLost(N + 3));
    }

    @Test public void itWaitsForDns() {
        AddressRace r = new AddressRace(NONE, true, N, LIMIT, GRACE, 0);
        assertEquals(NONE, r.start(0));
        assertFalse(r.isLost(5));
        assertEquals(LIMIT, r.lookAgainAt());
        r.add(l("a", "b"));
        assertEquals(l("a"), r.start(400));
        r.add(l("b", "a", "c")); // another DNS, much the same
        r.noMore();
        assertEquals(l("b"), r.start(400 + N));
        assertEquals(l("c"), r.start(400 + 2 * N));
        assertEquals(NONE, r.start(400 + 3 * N));
        assertFalse("the first address has the whole time, whenever DNS named it", r.isLost(400 + LIMIT + LAST - 1));
        assertTrue(r.isLost(400 + LIMIT + LAST));
        assertEquals(LIMIT, r.leftMs(400));
    }

    @Test public void dnsDoesNotAnswerInTime() {
        AddressRace r = new AddressRace(NONE, true, N, LIMIT, GRACE, 0);
        assertFalse(r.isLost(LIMIT - 1));
        assertTrue(r.isLost(LIMIT));
    }

    @Test public void dnsHasNothing() {
        AddressRace r = new AddressRace(NONE, true, N, LIMIT, GRACE, 0);
        r.noMore();
        assertTrue(r.isLost(1));
        AddressRace s = new AddressRace(l("a"), true, N, LIMIT, GRACE, 0);
        s.start(0);
        s.failed("a");
        assertFalse("DNS may still name another one", s.isLost(1));
        s.noMore();
        assertTrue(s.isLost(2));
    }

    /** The first is silent, the second refuses: the third need not wait for its turn. */
    @Test public void aRefusalAmongSilentOnes() {
        AddressRace r = new AddressRace(l("a", "b", "c"), false, N, LIMIT, GRACE, 0);
        r.start(0);
        assertEquals(l("b"), r.start(N));
        assertEquals(NONE, r.start(N + 100));
        r.failed("b");
        assertEquals(l("c"), r.start(N + 100));
    }

    @Test public void nothingStartsAfterTheEnd() {
        AddressRace r = new AddressRace(l("a", "b"), false, N, 1_000, GRACE, 0);
        r.start(0);
        assertEquals(1_000, r.lookAgainAt());
        assertEquals(NONE, r.start(1_000 + N));
    }

    /** Eight addresses, seven of them blocked: the last is asked within the time a check has on a good link. */
    @Test public void theSixthIsStillAskedInTime() {
        AddressRace r = new AddressRace(l("a", "b", "c", "d", "e", "f"), false, N, LIMIT, GRACE, 0);
        long at = 0;
        String last = null;
        for (long t = 0; t < LIMIT; t += 50) for (String s : r.start(t)) {
            last = s;
            at = t;
        }
        assertEquals("f", last);
        assertEquals(5 * N, at);
    }

    @Test public void oneThatIsStillAnsweringHasMoreTime() { // REVIEW R250: its further questions
        AddressRace r = new AddressRace(l("a", "b", "c", "d", "e", "f", "g", "h", "i", "j"), false, N, LIMIT, GRACE, 100);
        long now = 100;
        int started = 0;
        while (now < 100 + LIMIT) {
            started += r.start(now).size();
            now = r.lookAgainAt();
        }
        assertEquals("one every 1.5 s", 7, started);
        assertEquals("the time for new ones is over", NONE, r.start(now));
        assertFalse("those that run go on", r.isLost(now));
        assertEquals(100 + LIMIT + LAST, r.lookAgainAt());
        for (String a : l("a", "b", "c", "d", "e", "f")) r.failed(a);
        assertEquals("nobody takes their places", NONE, r.start(now + 1));
        assertFalse(r.isLost(now + 1));
        r.failed("g");
        assertTrue("the last one has ended", r.isLost(now + 2));
        AddressRace s = new AddressRace(l("a"), false, N, LIMIT, GRACE, 100);
        s.start(100);
        assertTrue("and not for ever", s.isLost(100 + LIMIT + LAST));
        assertEquals("the first one has the whole time", LIMIT, s.leftMs(100));
        assertEquals("the last one some of it", AddressRace.LEAST_MS, s.leftMs(100 + LIMIT - 1));
        assertFalse("and as long as any other to go on with its questions", s.isLost(100 + LIMIT - 1 + AddressRace.LEAST_MS + GRACE));
        AddressRace dns = new AddressRace(NONE, true, N, LIMIT, GRACE, 100);
        assertTrue("without an address there is nothing to wait for", dns.isLost(100 + LIMIT));
    }
}
