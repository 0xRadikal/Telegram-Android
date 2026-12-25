package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import org.junit.Test;

public class FailoverPlannerTest {

    private static FailoverPlanner.Candidate c(String id, boolean web, boolean paused, long good, boolean tested, boolean failing) {
        return new FailoverPlanner.Candidate(id, web, paused, good, tested, failing);
    }

    @Test public void knownGoodByLatencyThenUntestedThenFailingThenPausedLast() {
        assertEquals(Arrays.asList("fast", "slow", "new", "broken", "paused-ok"),
                FailoverPlanner.order(Arrays.asList(
                        c("broken", false, false, 90, true, true),
                        c("new", false, false, -1, false, false),
                        c("slow", false, false, 300, true, false),
                        c("paused-ok", false, true, 40, true, false),
                        c("current", false, false, 10, true, false),
                        c("fast", false, false, 80, true, false)), "current", false));
    }

    @Test public void webProxiesAreSkippedInBackground() {
        assertEquals(Arrays.asList("mt"), FailoverPlanner.order(Arrays.asList(
                c("web", true, false, 50, true, false), c("mt", false, false, 90, true, false)), null, true));
        assertEquals(Arrays.asList("web", "mt"), FailoverPlanner.order(Arrays.asList(
                c("web", true, false, 50, true, false), c("mt", false, false, 90, true, false)), null, false));
    }

    /** SPEC §12.5: leaving a members-only channel must never lock the user out. */
    @Test public void pausedListIsLastResortNotExcluded() {
        assertEquals(Arrays.asList("open-dead", "premium-1", "premium-2"), FailoverPlanner.order(Arrays.asList(
                c("premium-1", false, true, 60, true, false),
                c("open-dead", false, false, 100, true, true),
                c("premium-2", false, true, 70, true, false)), null, false));
    }
}
