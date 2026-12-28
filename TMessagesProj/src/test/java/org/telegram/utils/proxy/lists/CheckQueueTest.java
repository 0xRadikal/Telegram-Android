package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    @Test public void aRunningCheckHasTheHighestPriorityAskedFor() {
        CheckQueue q = new CheckQueue();
        q.request("s", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("f", false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        q.request("s", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);                     // upgraded while queued
        assertEquals(null, q.runningPriority("s"));
        assertEquals(Arrays.asList("f", "s"), q.dispatch());
        assertEquals(CheckQueue.Priority.FAILOVER, q.runningPriority("f"));
        assertEquals(CheckQueue.Priority.VISIBLE, q.runningPriority("s"));
        // Asked for again while it runs (REVIEW R197): its second try goes with the highest of these, not the first.
        assertTrue(q.request("s", false, CheckQueue.Priority.USER, NOW, 0, false));
        assertEquals(CheckQueue.Priority.USER, q.runningPriority("s"));
        assertTrue(q.request("s", false, CheckQueue.Priority.SWEEP, NOW, 0, false));             // never lowered
        assertEquals(CheckQueue.Priority.USER, q.runningPriority("s"));
        assertEquals(0, q.queuedCount());                                                       // and not asked twice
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

    @Test public void theListInFrontGoesFirst() { // REVIEW R203
        CheckQueue q = new CheckQueue(1);
        for (String id : Arrays.asList("a1", "a2", "b1", "b2")) q.request(id, false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("bw", true, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("av", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.request("bv", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.request("af", false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        q.request("bf", false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        q.request("au", false, CheckQueue.Priority.USER, NOW, 0, false);
        q.request("bu", false, CheckQueue.Priority.USER, NOW, 0, false);
        final Set<String> b = new HashSet<>(Arrays.asList("b1", "b2", "bw", "bv", "bf", "bu"));
        q.setInFront(b);
        b.clear();                                                                               // it has a copy
        // Auto-switch's candidates and Check Now keep the order they were asked in.
        assertEquals(Arrays.asList("af", "bf", "au", "bu", "bv", "av", "b1"), drain(q, 7));
        q.setInFront(new HashSet<>(Collections.singletonList("a2")));                            // the user goes to another tab
        assertTrue(q.isInFront("a2") && !q.isInFront("b2"));
        assertEquals(Arrays.asList("a2", "a1", "b2", "bw"), drain(q, 4));
    }

    @Test public void theRowsThatCameLastGoFirst() { // REVIEW R204
        CheckQueue q = new CheckQueue(1);
        long t = 5_000;                                                                          // a monotonic clock
        q.request("s", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("retry", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);                  // a second try: no row came with it
        for (String id : Arrays.asList("a1", "a2", "a3")) { q.request(id, false, CheckQueue.Priority.VISIBLE, NOW, 0, false); q.shown(id, t); t += 10; }
        q.request("w", true, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.shown("w", t);                                                                         // 30 ms after the first: with it
        t += 70;
        for (String id : Arrays.asList("b1", "b2")) { q.request(id, false, CheckQueue.Priority.VISIBLE, NOW, 0, false); q.shown(id, t); t += 10; }
        t += 5_000;
        q.request("a2", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);                      // the user scrolls back
        q.shown("a2", t);
        q.shown("nobody", t);                                                                    // reused, not queued
        q.request("u", false, CheckQueue.Priority.USER, NOW, 0, false);
        assertEquals(Arrays.asList("u", "a2", "b1", "b2", "a1", "a3", "w", "retry", "s"), drain(q, 9));
        // The list in front of the user goes before the other lists' rows, whenever those came.
        q.setInFront(new HashSet<>(Arrays.asList("c", "s")));
        q.request("s", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.request("c", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.shown("c", t);
        q.request("d", false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.shown("d", t + 1_000);
        assertEquals(Arrays.asList("c", "d", "s"), drain(q, 3));
    }

    /** The next n checks, each started when the one before it has ended. */
    private static List<String> drain(CheckQueue q, int n) {
        final List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final List<String> started = q.dispatch();
            assertEquals(1, started.size());
            out.addAll(started);
            q.finished(started.get(0));
        }
        return out;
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

    @Test public void checkNowAndFailoverDoNotWaitForBackgroundChecks() {
        // Round 15: eight background checks of dead proxies hold every slot for 10 s each; the user's Check Now and
        // failover start at once in the engine's extra slots, and rows on screen still wait.
        CheckQueue q = new CheckQueue(CheckQueue.MAX_IN_FLIGHT_ENGINE, CheckQueue.URGENT_EXTRA_ENGINE);
        for (int i = 0; i < 8; i++) q.request("dead" + i, false, CheckQueue.Priority.SWEEP, NOW, 0, true);
        assertEquals(8, q.dispatch().size());
        q.request("row", false, CheckQueue.Priority.VISIBLE, NOW, 0, true);
        q.request("mine", false, CheckQueue.Priority.USER, NOW, 0, true);
        assertEquals(Collections.singletonList("mine"), q.dispatch());
        for (int i = 0; i < 4; i++) q.request("fo" + i, false, CheckQueue.Priority.FAILOVER, NOW, 0, true);
        assertEquals(Arrays.asList("fo0", "fo1", "fo2"), q.dispatch());   // 12 at most: 8 + 4
        assertEquals(12, q.runningCount());
        q.finished("dead0");
        assertEquals(Collections.singletonList("fo3"), q.dispatch());     // a freed slot: failover first
        q.finished("dead1");
        assertEquals(Collections.emptyList(), q.dispatch());              // 11 running: the row waits for 8
        for (int i = 2; i < 6; i++) q.finished("dead" + i);
        assertEquals(Collections.singletonList("row"), q.dispatch());
    }

    @Test public void withoutTheEngineCheckNowWaitsItsTurnFirst() {
        // tgnet's own queue holds whatever goes beyond 4: no extra slots, but Check Now goes before rows and sweeps.
        CheckQueue q = new CheckQueue(CheckQueue.MAX_IN_FLIGHT);
        for (int i = 0; i < 4; i++) q.request("s" + i, false, CheckQueue.Priority.SWEEP, NOW, 0, true);
        q.dispatch();
        q.request("row", false, CheckQueue.Priority.VISIBLE, NOW, 0, true);
        q.request("mine", false, CheckQueue.Priority.USER, NOW, 0, true);
        q.request("fo", false, CheckQueue.Priority.FAILOVER, NOW, 0, true);
        assertEquals(Collections.emptyList(), q.dispatch());
        q.finished("s0");
        assertEquals(Collections.singletonList("fo"), q.dispatch());
        q.finished("s1");
        assertEquals(Collections.singletonList("mine"), q.dispatch());
        q.finished("s2");
        assertEquals(Collections.singletonList("row"), q.dispatch());
    }

    @Test(expected = IllegalArgumentException.class) public void negativeExtraIsRefused() {
        new CheckQueue(8, -1);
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

    @Test public void theDeadOnesGoLast() { // REVIEW R205, R210
        CheckQueue q = new CheckQueue(1);
        for (String id : Arrays.asList("dead1", "dead2", "good1", "new", "good2")) {
            q.known(id, id.startsWith("good"), id.startsWith("dead"));
            q.request(id, false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        }
        assertEquals(Arrays.asList("good1", "new", "good2"), drain(q, 3));
        q.request("good1", false, CheckQueue.Priority.SWEEP, NOW, 0, false);                      // its second try, asked for last
        assertEquals("before those that were dead", Arrays.asList("good1", "dead1", "dead2"), drain(q, 3));
        // On screen they go last among those that came with them, not behind the rows that were there before.
        for (String id : Arrays.asList("s1", "s2")) q.request(id, false, CheckQueue.Priority.VISIBLE, NOW, 0, false);
        q.known("dead1", false, true);
        for (String id : Arrays.asList("dead1", "good1")) { q.request(id, false, CheckQueue.Priority.VISIBLE, NOW, 0, false); q.shown(id, 5_000); }
        assertEquals(Arrays.asList("good1", "dead1", "s1", "s2"), drain(q, 4));
        // Auto-switch and Check Now ask in the order that was wanted.
        for (String id : Arrays.asList("dead2", "good2")) q.request(id, false, CheckQueue.Priority.FAILOVER, NOW, 0, false);
        assertEquals(Arrays.asList("dead2", "good2"), drain(q, 2));
        // It has answered since, or the app says so: no longer a dead one.
        q.request("dead1", false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        q.dispatch();
        q.finished("dead1", 1_000, true);
        q.known("dead2", false, false);
        for (String id : Arrays.asList("dead1", "dead2", "new")) q.request(id, false, CheckQueue.Priority.SWEEP, NOW, 0, false);
        assertEquals(Arrays.asList("dead1", "dead2", "new"), drain(q, 3));
    }

    @Test public void onlyTheFirstSilenceOfOneThatWorkedIsNews() { // REVIEW R210
        CheckPace pace = new CheckPace(8);
        CheckQueue q = new CheckQueue(8, 0, pace);
        pace.linkIsQuick(0);
        for (int round = 0; round < 3; round++) {                         // three that worked, five that were dead: first and further tries
            for (int i = 0; i < 8; i++) {
                if (round == 0) q.known("p" + i, i < 3, i >= 3);
                q.request("p" + i, false, CheckQueue.Priority.SWEEP, NOW, 0, true);
            }
            assertEquals(8, q.dispatch(round * 10_000 + 1_000).size());
            for (int i = 0; i < 8; i++) q.finished("p" + i, round * 10_000 + 11_000, false);
        }
        assertFalse("three silences that say something", pace.inDoubt());
        q.known("late", true, false);
        q.request("late", false, CheckQueue.Priority.SWEEP, NOW, 0, true);
        q.dispatch(31_000);
        q.finished("late", 41_000, false);
        assertTrue("the fourth", pace.inDoubt());
    }

    @Test public void oneThatHasJustAnsweredIsNews() { // REVIEW R210
        CheckPace pace = new CheckPace(8);
        CheckQueue q = new CheckQueue(8, 0, pace);
        for (int i = 0; i < 8; i++) q.request("p" + i, false, CheckQueue.Priority.SWEEP, NOW, 0, true); // never asked
        q.dispatch(0);
        for (int i = 0; i < 8; i++) q.finished("p" + i, 500, true);
        for (int i = 0; i < 8; i++) q.request("p" + i, false, CheckQueue.Priority.SWEEP, NOW, 0, true); // Test All, right after
        q.dispatch(1_000);
        for (int i = 0; i < 8; i++) q.finished("p" + i, 11_000, false);
        assertTrue("all eight are silent now", pace.inDoubt());
    }

    /** Finishes a running check, as the app does with its result. */
    private static void ask(CheckQueue q, int from, int to) {
        for (int i = from; i < to; i++) q.request("p" + i, false, CheckQueue.Priority.SWEEP, 1_000, 0, true);
    }

    @Test public void aSlowLinkRunsFewerAtOnce() {
        // REVIEW R189: an answer after 7 s among eight: four from now on.
        CheckQueue q = new CheckQueue(CheckQueue.MAX_IN_FLIGHT_ENGINE, CheckQueue.URGENT_EXTRA_ENGINE, new CheckPace(8));
        ask(q, 0, 30);
        assertEquals(8, q.dispatch(0).size());
        q.finished("p0", 7_000, true);
        assertEquals("seven still run", 0, q.dispatch(7_000).size());
        q.finished("p1", 7_100, true);
        q.finished("p2", 7_100, true);
        q.finished("p3", 7_100, true);
        assertEquals(0, q.dispatch(7_100).size());
        q.finished("p4", 7_200, true);
        assertEquals("three run: one more", 1, q.dispatch(7_200).size());
        assertEquals(4, q.runningCount());
    }

    @Test public void theUrgentExtraShrinksWithThePace() {
        CheckPace pace = new CheckPace(8);
        CheckQueue q = new CheckQueue(8, 4, pace);
        ask(q, 0, 8);
        q.dispatch(0);
        for (int i = 0; i < 8; i++) q.finished("p" + i, 10_000, false); // silence: two at once
        assertEquals(2, pace.limit());
        for (int i = 0; i < 6; i++) q.request("f" + i, false, CheckQueue.Priority.FAILOVER, 1_000, 0, true);
        ask(q, 10, 20);
        assertEquals("two, and one of the four extra", java.util.Arrays.asList("f0", "f1", "f2"), q.dispatch(10_000));
        q.finished("f0", 10_300, true);  // quick: full speed, and the extra with it
        assertEquals("the rest of failover, then the list, up to eight", 6, q.dispatch(10_300).size());
        assertEquals(8, q.runningCount());
    }

    @Test public void rowsOnScreenDoNotWaitForThoseNobodySees() { // REVIEW R208
        CheckQueue q = new CheckQueue(8, 4, new CheckPace(8));
        ask(q, 0, 1);
        q.dispatch(0);
        q.finished("p0", 300, true);                                     // quick: the link carries more
        for (int i = 10; i < 30; i++) q.known("p" + i, true, false);
        ask(q, 10, 30);
        assertEquals("and no more of these", 8, q.dispatch(300).size()); // dead since: each holds its place for 10 s
        for (int i = 0; i < 5; i++) {
            q.known("row" + i, true, false);
            q.request("row" + i, false, CheckQueue.Priority.VISIBLE, 1_000, 0, true);
            q.shown("row" + i, 1_000 + 20 * i);
        }
        assertEquals("the list may still be moving", 0, q.dispatch(1_179).size());
        assertEquals("it is looked at again when it has come to rest", 1, q.nextLookMs(1_179));
        assertEquals("four of them at once", Arrays.asList("row0", "row1", "row2", "row3"), q.dispatch(1_180));
        assertEquals("nothing more to wait for", -1, q.nextLookMs(1_180));
        for (int i = 0; i < 5; i++) q.request("mine" + i, false, CheckQueue.Priority.USER, 1_000, 0, true);
        assertEquals("nor does Check Now wait for them", Arrays.asList("mine0", "mine1", "mine2", "mine3"), q.dispatch(1_200));
        assertEquals(16, q.runningCount());
        for (int i = 0; i < 4; i++) q.finished("mine" + i, 1_500, true);
        assertEquals("their places are no row's", Collections.singletonList("mine4"), q.dispatch(1_500));
        q.finished("mine4", 1_800, true);
        q.finished("row0", 1_800, true);
        assertEquals(Collections.singletonList("row4"), q.dispatch(1_800));
        q.finished("row1", 1_900, true);
        assertEquals("a row's place is not the sweep's", 0, q.dispatch(1_900).size());
    }

    @Test public void failoverHasNoMoreThanItsFourUnlessRowsHaveTaken() { // REVIEW R208: run 51453194364, sixteen at once on GPRS
        CheckQueue q = new CheckQueue(8, 4, new CheckPace(8));
        ask(q, 0, 1);
        q.dispatch(0);
        q.finished("p0", 300, true);                                     // quick, a moment ago
        for (int i = 10; i < 30; i++) q.known("p" + i, true, false);
        ask(q, 10, 30);
        assertEquals(8, q.dispatch(300).size());
        for (int i = 0; i < 9; i++) q.known("f" + i, true, false);
        for (int i = 0; i < 9; i++) q.request("f" + i, false, CheckQueue.Priority.FAILOVER, 1_000, 0, true);
        assertEquals("its own four", 4, q.dispatch(400).size());
        for (int i = 0; i < 2; i++) q.finished("p" + (10 + i), 10_300, false);
        assertEquals("a place of the others is free: failover first", 2, q.dispatch(10_300).size());
        for (int i = 0; i < 6; i++) q.finished("p" + (12 + i), 10_400, false);
        assertEquals("the rest of failover's; the sweep waits until fewer than eight run in all", 3, q.dispatch(10_400).size());
        assertEquals(9, q.runningCount());
    }

    @Test public void onAQuickLinkTheSilentOnesHoldUpNobody() { // REVIEW R252
        CheckQueue q = new CheckQueue(8, 4, new CheckPace(8));
        ask(q, 0, 101);
        assertEquals(8, q.dispatch(0).size());
        assertEquals("nobody has answered yet: no look will change that", -1, q.nextLookMs(1_000));
        assertEquals("nobody has answered yet: each keeps its place", 0, q.dispatch(5_000).size());
        q.finished("p0", 5_100, false);
        assertEquals(1, q.dispatch(5_100).size());                       // p8
        q.finished("p8", 5_400, true);                                   // in 0.3 s
        assertEquals("the other seven have been silent for more than two seconds", 8, q.dispatch(5_400).size());
        assertEquals(15, q.runningCount());
        assertEquals("looked at again when the new ones have been silent as long", CheckQueue.HOLDS_UP_MS, q.nextLookMs(5_400));
        assertEquals(0, q.dispatch(5_400 + CheckQueue.HOLDS_UP_MS - 1).size());
        assertEquals(8, q.dispatch(5_400 + CheckQueue.HOLDS_UP_MS).size());
        assertEquals("sixteen silent ones and eight others are the most", 1, q.dispatch(5_400 + 2 * CheckQueue.HOLDS_UP_MS).size());
        assertEquals(24, q.runningCount());
        assertEquals("no more of them stop counting", 0, q.dispatch(5_400 + 3 * CheckQueue.HOLDS_UP_MS).size());
    }

    @Test public void oneQuickAnswerAmongSlowOnesFreesNoPlace() { // REVIEW R252: run 52376170702, fourteen at once on EDGE
        CheckQueue q = new CheckQueue(8, 4, new CheckPace(8));
        ask(q, 0, 101);
        q.dispatch(0);
        q.finished("p0", 900, true);                                     // in 0.9 s
        for (int i = 1; i < 4; i++) q.finished("p" + i, 4_000 + i, true); // and three in 4
        assertEquals(4, q.dispatch(4_100).size());
        assertEquals("four have been silent for long, and the link is not that quick", 0, q.dispatch(6_500).size());
    }

    @Test public void whoWorkedTheLastTimeKeepsItsPlace() { // REVIEW R252: a phone falls back to GPRS a moment after a quick answer
        CheckQueue q = new CheckQueue(8, 4, new CheckPace(8));
        for (int i = 0; i < 40; i++) q.known("p" + i, true, false);
        ask(q, 0, 40);
        q.dispatch(0);
        q.finished("p0", 300, true);
        assertEquals(1, q.dispatch(300).size());
        assertEquals("all eight are silent now, and it may be the link", 0, q.dispatch(9_000).size());
        assertEquals("nothing to come back for", -1, q.nextLookMs(9_000));
    }

    private static void failover(CheckQueue q, int from, int to) {
        for (int i = from; i < to; i++) q.request("f" + i, false, CheckQueue.Priority.FAILOVER, NOW, 0, true);
    }

    @Test public void whatFailoverNeedsNoMoreIsDropped() { // REVIEW R213
        CheckQueue q = new CheckQueue(8, 4);
        q.request("rows", false, CheckQueue.Priority.VISIBLE, NOW, 0, true);
        failover(q, 0, 16);
        assertEquals(12, q.dispatch().size());
        q.request("f15", false, CheckQueue.Priority.USER, NOW, 0, true);
        q.request("f14", false, CheckQueue.Priority.SWEEP, NOW, 0, true);
        q.request("mine", false, CheckQueue.Priority.USER, NOW, 0, true);
        final Map<String, CheckQueue.Priority> others = new HashMap<>();
        others.put("f3", CheckQueue.Priority.SWEEP);                     // this one runs
        others.put("f14", CheckQueue.Priority.SWEEP);
        others.put("f15", CheckQueue.Priority.USER);
        others.put("rows", CheckQueue.Priority.SWEEP);                   // asked for with another priority
        assertEquals("those the others want as well", Arrays.asList("f14", "f15"), q.release(CheckQueue.Priority.FAILOVER, others));
        assertFalse("nobody else has asked for it", q.isQueued("f12"));
        assertFalse(q.isQueued("f13"));
        assertEquals("what runs, runs", 12, q.runningCount());
        for (int i = 0; i < 12; i++) q.finished("f" + i);
        assertEquals("the others' own priorities hold", Arrays.asList("f15", "mine", "rows", "f14"), q.dispatch());
    }

    @Test public void whatTheUserAsksForGoesBeforeFailoversLongTail() { // REVIEW R214
        CheckQueue q = new CheckQueue(8, 4);
        failover(q, 0, 31);
        assertEquals(12, q.dispatch().size());
        q.request("f25", false, CheckQueue.Priority.USER, NOW, 0, true); // one of the candidates
        q.request("mine", false, CheckQueue.Priority.USER, NOW, 0, true); // and one that is not
        q.request("row", false, CheckQueue.Priority.VISIBLE, NOW, 0, true);
        q.request("f28", false, CheckQueue.Priority.VISIBLE, NOW, 0, true); // a candidate that is on screen: no reason to go first
        for (int i = 0; i < 3; i++) q.finished("f" + i);
        assertEquals(Arrays.asList("f25", "mine", "f12"), q.dispatch());
        assertEquals("still failover's: its failure is not stored", CheckQueue.Priority.FAILOVER, q.runningPriority("f25"));
        for (int i = 3; i < 11; i++) q.finished("f" + i);
        assertEquals(8, q.dispatch().size());                            // f13 to f20, and nine are left
        q.request("mine2", false, CheckQueue.Priority.USER, NOW, 0, true);
        q.finished("f11");
        assertEquals("nine are more than its best eight", Collections.singletonList("mine2"), q.dispatch());
        q.finished("f12");
        assertEquals(Collections.singletonList("f21"), q.dispatch());
        q.request("mine3", false, CheckQueue.Priority.USER, NOW, 0, true);
        q.finished("f13");
        assertEquals("eight or fewer go first", Collections.singletonList("f22"), q.dispatch());
    }

    @Test public void onALinkNotKnownToBeQuickRowsOnScreenWait() { // REVIEW R208
        CheckQueue q = new CheckQueue(8, 4, new CheckPace(8));
        for (int i = 0; i < 10; i++) q.known("p" + i, true, false);
        ask(q, 0, 10);
        q.dispatch(0);
        q.request("row", false, CheckQueue.Priority.VISIBLE, 1_000, 0, true);
        q.shown("row", 1_000);
        assertEquals("nobody has answered yet", 0, q.dispatch(2_000).size());
        q.finished("p0", 2_500, true);                                   // slowly
        assertEquals("the next free place is the row's", Collections.singletonList("row"), q.dispatch(2_500));
        q.finished("row", 3_000, true);                                  // quickly
        assertEquals(1, q.dispatch(3_000).size());
        q.request("late", false, CheckQueue.Priority.VISIBLE, 1_000, 0, true);
        q.shown("late", 3_000 + CheckPace.TRUST_MS - 200);
        assertEquals("three minutes later nobody knows any more", 0, q.dispatch(3_000 + CheckPace.TRUST_MS).size());
        assertEquals("a moment before it would have had its place", 1, q.dispatch(3_000 + CheckPace.TRUST_MS - 1).size());
    }

    @Test public void aCheckSilentForTooLongHoldsNobodyUp() {
        CheckQueue q = new CheckQueue(8, 0, new CheckPace(8));
        ask(q, 0, 12);
        q.dispatch(0);
        for (int i = 0; i < 8; i++) q.finished("p" + i, 6_500, true);   // slow: four at once
        assertEquals(4, q.dispatch(6_500).size());                       // p8 to p11
        ask(q, 20, 30);
        assertEquals("no answer at this pace yet: every one counts for as long as it can take", 6_500, q.nextLookMs(12_000));
        q.finished("p8", 11_500, true);                                   // answers take 5 s: 7.5 s is too long
        assertEquals(1, q.dispatch(11_500).size());                      // p20
        assertEquals("p9, p10 and p11 stop counting 7.5 s after their start", 2_500, q.nextLookMs(11_500));
        assertEquals(0, q.dispatch(13_999).size());
        assertEquals(3, q.dispatch(14_000).size());
        assertEquals("the dead ones still run: seven in all", 7, q.runningCount());
        assertEquals(5_000, q.nextLookMs(14_000));                       // p20
        q.cancel(CheckQueue.Priority.SWEEP);
        assertEquals("nothing waits", -1, q.nextLookMs(14_000));
    }

    @Test public void aWebCheckHoldsNobodyUpForLongerThanOthersTake() { // REVIEW R218: it may take thirty, and nobody has answered yet
        CheckPace pace = new CheckPace(8);
        CheckQueue q = new CheckQueue(8, 4, pace);
        ask(q, 0, 7);
        q.dispatch(0);
        for (int i = 0; i < 7; i++) q.finished("p" + i, 10_000, false);  // silence: two at once from now on
        assertEquals(2, pace.limit());
        q.request("web", true, CheckQueue.Priority.SWEEP, NOW, 0, true);
        assertEquals(Collections.singletonList("web"), q.dispatch(10_000));
        q.request("tls", false, true, CheckQueue.Priority.SWEEP, NOW, 0, 0L);
        q.request("plain", false, CheckQueue.Priority.SWEEP, NOW, 0, true);
        assertEquals("one place is left, and the next one needs two", Collections.emptyList(), q.dispatch(13_000));
        assertEquals("it is looked at again when the WEB check stops counting", 9_000, q.nextLookMs(13_000));
        assertEquals(Collections.emptyList(), q.dispatch(21_999));
        assertEquals(Collections.singletonList("tls"), q.dispatch(22_000));
        assertEquals(2, q.runningCount());
    }

    @Test public void aFakeTlsCheckCountsAsTwoOnASlowLink() {
        // Run 50920962642: with every check counted alike, 12 of 34 working fake-TLS proxies still failed on GPRS.
        CheckQueue q = new CheckQueue(8, 0, new CheckPace(8));
        ask(q, 0, 8);
        q.dispatch(0);
        for (int i = 0; i < 8; i++) q.finished("p" + i, 6_500, true);   // slow: four at once from now on
        ask(q, 10, 12);
        q.dispatch(6_500);
        q.finished("p10", 11_000, true);                                 // plain answers take 4.5 s: 6.75 s of patience
        q.finished("p11", 11_000, true);
        for (int i = 0; i < 6; i++) q.request("t" + i, false, true, CheckQueue.Priority.SWEEP, 1_000, 0, 0L);
        ask(q, 20, 30);
        assertEquals("two fake-TLS ones weigh four", java.util.Arrays.asList("t0", "t1"), q.dispatch(11_000));
        q.finished("t0", 17_100, true);                                  // 6.1 s: neither fast nor slow for one
        assertEquals("in turn, not a plain one past it", java.util.Arrays.asList("t2"), q.dispatch(17_100));
        assertEquals("one that is silent keeps its weight until it ends", 0, q.dispatch(19_000).size());
        assertEquals("so there is no time to look again at", -1, q.nextLookMs(19_000));
        q.cancel(CheckQueue.Priority.SWEEP);
        ask(q, 20, 30);
        q.finished("t1", 21_000, false);
        assertEquals("beside one fake-TLS check, two plain ones", 2, q.dispatch(21_000).size());
        assertEquals("which do run out of patience", 6_750, q.nextLookMs(21_000));
        q.finished("t2", 22_000, true);
        assertEquals("then four plain ones", 2, q.dispatch(22_000).size());
    }

    @Test public void oneHeavyCheckRunsWhereEvenTwoIsTooMuch() {
        CheckPace pace = new CheckPace(8);
        CheckQueue q = new CheckQueue(8, 0, pace);
        ask(q, 0, 8);
        q.dispatch(0);
        for (int i = 0; i < 8; i++) q.finished("p" + i, 10_000, false);  // silence: two at once
        assertEquals(2, pace.limit());
        ask(q, 20, 21);
        q.request("t", false, true, CheckQueue.Priority.SWEEP, 1_000, 0, 0L);
        assertEquals("a plain one, and the fake-TLS one waits for its end", java.util.Arrays.asList("p20"), q.dispatch(10_000));
        q.finished("p20", 14_000, true);
        assertEquals(java.util.Arrays.asList("t"), q.dispatch(14_000));
        ask(q, 21, 23);
        assertEquals("which has the link to itself", 0, q.dispatch(14_100).size());
        q.finished("t", 14_900, true);                                   // quick: full speed, and kinds no longer matter
        for (int i = 0; i < 8; i++) q.request("u" + i, false, true, CheckQueue.Priority.SWEEP, 1_000, 0, 0L);
        assertEquals(8, q.dispatch(14_900).size());
    }

    @Test public void evenAtAReducedPaceNeverMoreThanTheEngineRunsAtOnce() {
        CheckQueue q = new CheckQueue(8, 0, new CheckPace(8));
        ask(q, 0, 60);
        q.dispatch(0);
        for (int i = 0; i < 8; i++) q.finished("p" + i, 6_500, true);
        q.dispatch(6_500);
        q.finished("p8", 11_500, true);
        for (long t = 11_500; t < 40_000; t += 500) q.dispatch(t);        // nothing ends, everything grows old
        assertEquals(8, q.runningCount());
    }

    @Test public void webChecksAndChecksThatNeverRanTeachNothing() {
        CheckPace pace = new CheckPace(8);
        CheckQueue q = new CheckQueue(8, 0, pace);
        q.request("w", true, CheckQueue.Priority.SWEEP, 1_000, 0, true);
        ask(q, 0, 7);
        assertEquals(8, q.dispatch(0).size());
        q.finished("w", 25_000, true);   // a WEB check takes up to 30 s by nature
        assertEquals(8, pace.limit());
        q.finished("p0");                 // the watchdog, or settings no check can use
        assertEquals(8, pace.limit());
        q.finished("p1", 10_000, false);
        assertEquals(7, pace.limit());
        q.finished("p1", 10_000, false); // twice: the second is no check
        assertEquals(7, pace.limit());
    }

    /** REVIEW R234: a blocked address of the same proxy took 7 s; the one that answered took one. That is no slow link. */
    @Test public void theTimeBeforeTheRightAddressIsNotTheLinks() {
        for (boolean another : new boolean[] {true, false}) {
            CheckPace pace = new CheckPace(8);
            CheckQueue q = new CheckQueue(8, 0, pace);
            ask(q, 0, 8);
            q.dispatch(0);
            q.beganAt("nobody", 5);
            if (another) {
                q.beganAt("p0", 7_000);
                q.beganAt("p0", 1_000);       // it does not go back
            }
            q.finished("p0", 8_000, true);
            assertEquals(another ? 8 : 4, pace.limit());
        }
    }

    @Test public void aProxyThatIsGoneIsDropped() { // REVIEW R222
        CheckQueue q = new CheckQueue(1);
        ask(q, 0, 3);
        assertEquals(java.util.Collections.singletonList("p0"), q.dispatch(0));
        q.drop("p1");
        q.drop("p0");                     // it runs: that check goes on
        q.drop("nobody");
        assertFalse(q.isQueued("p1"));
        assertTrue(q.isRunning("p0"));
        assertEquals(1, q.queuedCount());
        q.finished("p0", 1_000, true);
        assertEquals(java.util.Collections.singletonList("p2"), q.dispatch(1_000));
    }

    @Test public void withoutAPaceNothingChanges() {
        CheckQueue q = new CheckQueue(CheckQueue.MAX_IN_FLIGHT);
        ask(q, 0, 9);
        assertEquals(4, q.dispatch(0).size());
        for (int i = 0; i < 4; i++) q.finished("p" + i, 10_000, false);
        assertEquals(4, q.dispatch(10_000).size());
        assertEquals(-1, q.nextLookMs(10_000));
    }
}
