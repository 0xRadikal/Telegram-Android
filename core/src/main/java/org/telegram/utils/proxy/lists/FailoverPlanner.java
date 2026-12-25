package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * SPEC §5.4/§5.5/§12.5: the order in which failover tests candidates.
 * Active lists first (known-good by last good latency, then never tested, then recently failing), then paused
 * lists as LAST RESORT so leaving a members-only channel can never lock the user out. WEB proxies are not
 * candidates while the app is in the background. The scheduler tests the first {@link Limits#FAILOVER_TOP_N}
 * and only then expands.
 */
public final class FailoverPlanner {
    private FailoverPlanner() {}

    public static final class Candidate {
        public final String id;
        public final boolean web;
        public final boolean paused;         // its only lists are paused (membership ended)
        public final long lastGoodLatencyMs; // -1 if it never passed a check
        public final boolean everTested;
        public final boolean lastCheckFailed;

        public Candidate(String id, boolean web, boolean paused, long lastGoodLatencyMs, boolean everTested, boolean lastCheckFailed) {
            this.id = id;
            this.web = web;
            this.paused = paused;
            this.lastGoodLatencyMs = lastGoodLatencyMs;
            this.everTested = everTested;
            this.lastCheckFailed = lastCheckFailed;
        }
    }

    /** @param failedCurrent the proxy that just failed (excluded), or null */
    public static List<String> order(List<Candidate> pool, String failedCurrent, boolean appInBackground) {
        List<Candidate> active = new ArrayList<>(), paused = new ArrayList<>();
        for (Candidate c : pool) {
            if (c.id.equals(failedCurrent)) continue;
            if (c.web && appInBackground) continue;
            (c.paused ? paused : active).add(c);
        }
        Comparator<Candidate> cmp = new Comparator<Candidate>() {
            @Override public int compare(Candidate a, Candidate b) {
                int ga = group(a), gb = group(b);
                if (ga != gb) return ga - gb;
                if (ga == 0) return Long.compare(a.lastGoodLatencyMs, b.lastGoodLatencyMs);
                return 0; // stable: keep the list's own order inside a group
            }
        };
        Collections.sort(active, cmp);
        Collections.sort(paused, cmp);
        List<String> out = new ArrayList<>(active.size() + paused.size());
        for (Candidate c : active) out.add(c.id);
        for (Candidate c : paused) out.add(c.id);
        return out;
    }

    /** 0: passed before and not failing now; 1: never tested; 2: failing now (tested, last check failed). */
    private static int group(Candidate c) {
        if (c.lastGoodLatencyMs >= 0 && !c.lastCheckFailed) return 0;
        if (!c.everTested) return 1;
        return 2;
    }
}
