package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class ProxyHealthTest {

    private static final long NOW = 1_796_515_200_000L;

    private static ListsState.ProxyMeta meta() {
        ListsState.ProxyMeta m = new ListsState.ProxyMeta();
        m.proxyId = "p";
        return m;
    }

    @Test public void successResetsFailuresAndKeepsTheLastGoodLatency() {
        ListsState.ProxyMeta m = meta();
        ProxyHealth.applyCheck(m, NOW, -1);
        ProxyHealth.applyCheck(m, NOW + 1, -1);
        assertEquals(2, m.failStreak);
        assertEquals(-1, m.lastGoodLatencyMs);
        assertEquals(0, m.lastOkAt);
        ProxyHealth.applyCheck(m, NOW + 2, 0);                         // 0 ms is a real result, not a failure
        assertEquals(0, m.failStreak);
        assertEquals(0, m.lastGoodLatencyMs);
        assertEquals(NOW + 2, m.lastOkAt);
        ProxyHealth.applyCheck(m, NOW + 3, -1);
        assertEquals(0, m.lastGoodLatencyMs);                      // the last good value stays for ordering
        assertEquals(NOW + 3, m.lastCheckAt);
        assertTrue(ProxyHealth.lastCheckFailed(m));
    }

    @Test public void removeUnavailableTakesAStoredFailureAndSparesCurrentAndPinned() {
        ListsState.ProxyMeta m = meta();
        assertFalse(ProxyHealth.qualifiesForRemoval(m, false));    // never checked: unknown, not unavailable
        ProxyHealth.applyCheck(m, NOW, 120);
        assertFalse(ProxyHealth.qualifiesForRemoval(m, false));    // it answered
        ProxyHealth.applyCheck(m, NOW + 1, -1);
        assertTrue(ProxyHealth.qualifiesForRemoval(m, false));     // its last stored check failed (the second in a row)
        assertFalse(ProxyHealth.qualifiesForRemoval(m, true));     // the current proxy
        m.pinned = true;
        assertFalse(ProxyHealth.qualifiesForRemoval(m, false));
        m.pinned = false;
        ProxyHealth.applyCheck(m, NOW + 2, 300);
        assertFalse(ProxyHealth.qualifiesForRemoval(m, false));    // it answered again
        assertFalse(ProxyHealth.qualifiesForRemoval(null, false));
    }

    @Test public void candidatesFeedTheFailoverOrder() {
        ListsState.ProxyMeta good = meta();
        ProxyHealth.applyCheck(good, NOW, 120);
        ListsState.ProxyMeta failing = meta();
        ProxyHealth.applyCheck(failing, NOW, 50);
        ProxyHealth.applyCheck(failing, NOW + 1, -1);
        List<FailoverPlanner.Candidate> pool = Arrays.asList(
                ProxyHealth.candidate("failing", false, false, failing),
                ProxyHealth.candidate("new", false, false, null),
                ProxyHealth.candidate("good", false, false, good));
        assertEquals(Arrays.asList("good", "new", "failing"), FailoverPlanner.order(pool, null, false));
    }

    @Test public void failoverTriesTheTopEightFirst() {
        List<String> order = new ArrayList<>();
        for (int i = 0; i < 11; i++) order.add("p" + i);
        List<List<String>> batches = ProxyHealth.failoverBatches(order);
        assertEquals(2, batches.size());
        assertEquals(order.subList(0, 8), batches.get(0));
        assertEquals(order.subList(8, 11), batches.get(1));
        assertEquals(Collections.singletonList(Arrays.asList("a", "b")), ProxyHealth.failoverBatches(Arrays.asList("a", "b")));
        assertTrue(ProxyHealth.failoverBatches(Collections.<String>emptyList()).isEmpty());
    }
}
