package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** SPEC §11.3: which sponsored placements count, and the bounded tie-break for automatic choices. */
public final class PlacementRules {
    private PlacementRules() {}

    /** A proxy offered to an automatic choice (Fastest row, first connection after adding, failover). */
    public static final class Candidate {
        public final String id;
        public final long latencyMs;      // last measured latency, or -1 if unknown
        public final boolean healthy;     // see healthy(...)
        public final int sponsoredRank;   // 1..3 if an active placement, else 0

        public Candidate(String id, long latencyMs, boolean healthy, int sponsoredRank) {
            this.id = id;
            this.latencyMs = latencyMs;
            this.healthy = healthy;
            this.sponsoredRank = sponsoredRank;
        }
    }

    /**
     * Rule 5 "healthy": the most recent check passed and, if there is an earlier check, it passed too.
     * (A freshly added proxy with one passed check is healthy; one failure in the last two is not.)
     */
    public static boolean healthy(Boolean lastCheckOk, Boolean previousCheckOk) {
        return Boolean.TRUE.equals(lastCheckOk) && (previousCheckOk == null || previousCheckOk);
    }

    /** Rules 1, 2: verified curator only, inside [from, until), at most 3, unique ranks, ordered by rank. */
    public static List<ListDocument.Entry> activePlacements(List<ListDocument.Entry> entries, boolean curatorVerified, long nowSec) {
        List<ListDocument.Entry> active = new ArrayList<>();
        if (!curatorVerified) return active;
        boolean[] taken = new boolean[Limits.MAX_PLACEMENTS + 1];
        List<ListDocument.Entry> sorted = new ArrayList<>();
        for (ListDocument.Entry e : entries) {
            ListDocument.Placement p = e.placement;
            if (p != null && p.rank >= 1 && p.rank <= Limits.MAX_PLACEMENTS && p.from <= nowSec && nowSec < p.until) sorted.add(e);
        }
        Collections.sort(sorted, new Comparator<ListDocument.Entry>() {
            @Override public int compare(ListDocument.Entry a, ListDocument.Entry b) {
                if (a.placement.rank != b.placement.rank) return a.placement.rank - b.placement.rank;
                return a.position - b.position;
            }
        });
        for (ListDocument.Entry e : sorted) {
            if (taken[e.placement.rank]) continue;
            taken[e.placement.rank] = true;
            active.add(e);
        }
        return active;
    }

    /**
     * Rule 5: the fastest healthy candidate, unless a sponsored one is inside the band
     * (latency ≤ best × 1.25 AND ≤ best + 150 ms); among those, the lowest rank, then the lowest latency.
     * @return the chosen id, or null if no candidate is healthy with a known latency.
     */
    public static String choose(List<Candidate> candidates, boolean preferSponsored) {
        Candidate fastest = null;
        for (Candidate c : candidates) {
            if (!c.healthy || c.latencyMs < 0) continue;
            if (fastest == null || c.latencyMs < fastest.latencyMs) fastest = c;
        }
        if (fastest == null) return null;
        if (!preferSponsored) return fastest.id;
        long best = fastest.latencyMs;
        Candidate pick = null;
        for (Candidate c : candidates) {
            if (!c.healthy || c.latencyMs < 0 || c.sponsoredRank <= 0) continue;
            if (c.latencyMs > best * Limits.SPONSOR_BAND_RATIO || c.latencyMs > best + Limits.SPONSOR_BAND_ABS_MS) continue;
            if (pick == null || c.sponsoredRank < pick.sponsoredRank
                    || (c.sponsoredRank == pick.sponsoredRank && c.latencyMs < pick.latencyMs)) {
                pick = c;
            }
        }
        return pick != null ? pick.id : fastest.id;
    }
}
