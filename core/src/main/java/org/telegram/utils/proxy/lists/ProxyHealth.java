package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.List;

/**
 * SPEC §5.4: what a finished check changes in a proxy's stored metadata, and which proxies "Remove unavailable"
 * may remove. Wall-clock times only (R24), so the state survives reboots.
 */
public final class ProxyHealth {
    private ProxyHealth() {}

    /**
     * Records a finished check.
     * @param latencyMs the measured ping, or a negative number if the check failed
     */
    public static void applyCheck(ListsState.ProxyMeta meta, long now, long latencyMs) {
        meta.lastCheckAt = now;
        if (latencyMs >= 0) {
            meta.lastOkAt = now;
            meta.lastGoodLatencyMs = latencyMs;
            meta.failStreak = 0;
        } else if (meta.failStreak < Integer.MAX_VALUE) {
            meta.failStreak++;
        }
    }

    /** True if the last check failed (a proxy that was never checked is not "failing"). */
    public static boolean lastCheckFailed(ListsState.ProxyMeta meta) {
        return meta != null && meta.failStreak > 0;
    }

    /**
     * "Remove unavailable" (§5.4): its last stored check failed ({@link Limits#UNAVAILABLE_AFTER_FAILURES}); never the
     * current proxy and never a pinned one. A proxy that was never checked is unknown, not unavailable.
     */
    public static boolean qualifiesForRemoval(ListsState.ProxyMeta meta, boolean isCurrent) {
        return meta != null && !isCurrent && !meta.pinned && meta.failStreak >= Limits.UNAVAILABLE_AFTER_FAILURES;
    }

    /** The failover candidate as FailoverPlanner sees it. */
    public static FailoverPlanner.Candidate candidate(String id, boolean web, boolean paused, ListsState.ProxyMeta meta) {
        long good = meta != null ? meta.lastGoodLatencyMs : -1;
        boolean tested = meta != null && meta.lastCheckAt > 0;
        return new FailoverPlanner.Candidate(id, web, paused, good, tested, lastCheckFailed(meta));
    }

    /**
     * Failover tests the first {@link Limits#FAILOVER_TOP_N} candidates of the order and expands to the rest only if
     * all of them fail (§5.4). Returns the batches in the order they are tried.
     */
    public static List<List<String>> failoverBatches(List<String> order) {
        List<List<String>> batches = new ArrayList<>();
        int n = Math.min(Limits.FAILOVER_TOP_N, order.size());
        if (n > 0) batches.add(new ArrayList<>(order.subList(0, n)));
        if (order.size() > n) batches.add(new ArrayList<>(order.subList(n, order.size())));
        return batches;
    }
}
