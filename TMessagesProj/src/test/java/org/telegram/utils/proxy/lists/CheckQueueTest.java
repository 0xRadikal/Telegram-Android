package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class CheckQueueTest {

    private static final long NOW = 1_796_515_200_000L;

    @Test public void freshResultsAreReusedUnlessForced() {
        CheckQueue q = new CheckQueue();
        assertFalse(q.request("a", false, CheckQueue.Priority.VISIBLE, NOW, NOW - 60_000, false));    // 1 min old
        assertTrue(q.request("b", false, CheckQueue.Priority.VISIBLE, NOW, NOW - 120_000, false));    // 2 min old
        assertTrue(q.request("c", false, CheckQueue.Priority.VISIBLE, NOW, 0, false));                // never
        assertTrue(q.request("d", false, CheckQueue.Priority.VISIBLE, NOW, NOW + 60_000, false));     // clock moved back
        assertTrue(q.request("a", false, CheckQueue.Priority.VISIBLE, NOW, NOW - 60_000, true));      // "Test all"
        assertEquals(4, q.queuedCount());
    }

    @Test public void screensReuseResultsFor15MinutesFailoverFor2() {
        // Round 12: the proxy screens reuse a result for 15 minutes (coming back to the screen checks nothing again);
        // failover still asks for results younger than 2 minutes; the user's own request always checks.
        CheckQueue q = new CheckQueue();
        assertFalse(q.request("a", false, CheckQueue.Priority.SWEEP, NOW, NOW - 14 * 60_000, CheckQueue.STALE_MS));
        assertTrue(q.request("b", false, CheckQueue.Priority.SWEEP, NOW, NOW - 15 * 60_000, CheckQueue.STALE_MS));
        assertTrue(q.request("c", false, CheckQueue.Priority.FAILOVER, NOW, NOW - 3 * 60_000, CheckQueue.FRESH_MS));
        assertFalse(q.request("d", false, CheckQueue.Priority.FAILOVER, NOW, NOW - 60_000, CheckQueue.FRESH_MS));
        assertTrue(q.request("e", false, CheckQueue.Priority.VISIBLE, NOW, NOW - 1_000, 0));
        assertTrue(q.request("f", false, CheckQueue.Priority.VISIBLE, NOW, NOW + 60_000, CheckQueue.STALE_MS)); // clock moved back
        assertEquals(4, q.queuedCount());
        assertTrue(CheckQueue.isFresh(NOW, NOW - 119_999) && !CheckQueue.isFresh(NOW, NOW - 120_000));
        assertTrue(CheckQueue.isFresh(NOW, NOW - 119_999, CheckQueue.FRESH_MS));
    }

    @Test public void aRunningCheckKeepsItsPriority() {
        CheckQueue q = new CheckQueue();
        q.request("s", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("f", false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        q.request("s", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);                     // upgraded while queued
        assertEquals(null, q.runningPriority("s"));
        assertEquals(Arrays.asList("f", "s"), q.dispatch());
        assertEquals(CheckQueue.Priority.FAILOVER, q.runningPriority("f"));
        assertEquals(CheckQueue.Priority.VISIBLE, q.runningPriority("s"));
        q.finished("s");
        assertEquals(null, q.runningPriority("s"));
    }

    @Test public void atMostFourRunAndPriorityWins() {
        CheckQueue q = new CheckQueue();
        for (String id : Arrays.asList("s1", "s2", "s3")) q.request(id, false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        for (String id : Arrays.asList("v1", "v2")) q.request(id, false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.request("f1", false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        assertEquals(Arrays.asList("f1", "v1", "v2", "s1"), q.dispatch());
        assertEquals(Collections.<String>emptyList(), q.dispatch());                            // full
        q.finished("v1");
        assertEquals(Collections.singletonList("s2"), q.dispatch());
        assertEquals(4, q.runningCount());
    }

    @Test public void engineRunsAWholeFailoverBatchAtOnce() {
        CheckQueue q = new CheckQueue(CheckQueue.MAX_IN_FLIGHT_ENGINE);
        assertEquals(8, q.maxInFlight());
        for (int i = 0; i < 10; i++) q.request("f" + i, false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        assertEquals(Arrays.asList("f0", "f1", "f2", "f3", "f4", "f5", "f6", "f7"), q.dispatch());
        assertEquals(Collections.<String>emptyList(), q.dispatch());                            // full at 8
        q.finished("f3");
        assertEquals(Collections.singletonList("f8"), q.dispatch());
        assertEquals(8, q.runningCount());
        assertEquals(4, new CheckQueue().maxInFlight());                                        // without the engine
    }

    @Test(expected = IllegalArgumentException.class) public void aLimitBelowOneIsRefused() {
        new CheckQueue(0);
    }

    @Test public void webRunsAloneAndLast() {
        CheckQueue q = new CheckQueue();
        q.request("w1", true, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.request("w2", true, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.request("m1", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        List<String> first = q.dispatch();
        assertEquals(Arrays.asList("m1", "w1"), first);                                         // only one WEB at a time
        assertTrue(q.isQueued("w2"));
        q.finished("m1");
        assertEquals(Collections.<String>emptyList(), q.dispatch());                            // w2 waits for w1
        q.finished("w1");
        assertEquals(Collections.singletonList("w2"), q.dispatch());
    }

    @Test public void duplicatesAreMergedAndUpgraded() {
        CheckQueue q = new CheckQueue();
        q.request("s1", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("s2", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("s3", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("s4", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("x", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("x", false, CheckQueue.Priority.FAILOVER, NOW, 0, false);                    // failover needs it now
        assertEquals(5, q.queuedCount());
        assertEquals("x", q.dispatch().get(0));
        assertTrue(q.request("x", false, CheckQueue.Priority.FAILOVER, NOW, 0, false));        // running: not queued twice
        assertFalse(q.isQueued("x"));
    }

    @Test public void cancelDropsOnlyThatPriorityAndNotRunningChecks() {
        CheckQueue q = new CheckQueue();
        q.request("v1", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.dispatch();
        q.request("v2", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.request("f1", false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        q.cancel(CheckQueue.Priority.VISIBLE);
        assertFalse(q.isQueued("v2"));
        assertTrue(q.isQueued("f1"));
        assertTrue(q.isRunning("v1"));
    }
}
