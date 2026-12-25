package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class PlacementRulesTest {

    private static PlacementRules.Candidate c(String id, long ms, boolean healthy, int rank) {
        return new PlacementRules.Candidate(id, ms, healthy, rank);
    }

    /** The six cases published in examples/README.md (first run with a Python model; same answers required). */
    @Test public void bandCasesAtoF() {
        assertEquals("sponsored-1", PlacementRules.choose(Arrays.asList(c("organic-1", 80, true, 0), c("sponsored-1", 95, true, 1)), true));
        assertEquals("organic-1", PlacementRules.choose(Arrays.asList(c("organic-1", 80, true, 0), c("sponsored-1", 120, true, 1)), true));
        assertEquals("organic-1", PlacementRules.choose(Arrays.asList(c("organic-1", 80, true, 0), c("sponsored-1", 82, false, 1)), true));
        assertEquals("organic-1", PlacementRules.choose(Arrays.asList(c("organic-1", 700, true, 0), c("sponsored-1", 860, true, 1)), true));
        assertEquals("sp-rank1", PlacementRules.choose(Arrays.asList(c("organic-1", 100, true, 0), c("sp-rank2", 101, true, 2), c("sp-rank1", 118, true, 1)), true));
        assertEquals("sponsored-1", PlacementRules.choose(Arrays.asList(c("organic-1", 90, true, 0), c("sponsored-1", 70, true, 1)), true));
    }

    @Test public void preferenceOffMeansPlainFastest() {
        assertEquals("organic-1", PlacementRules.choose(Arrays.asList(c("organic-1", 80, true, 0), c("sponsored-1", 95, true, 1)), false));
    }

    @Test public void nothingHealthy() {
        assertNull(PlacementRules.choose(Arrays.asList(c("a", 80, false, 0), c("b", -1, true, 1)), true));
    }

    @Test public void healthyDefinition() {
        assertTrue(PlacementRules.healthy(true, null));             // first check passed: healthy
        assertTrue(PlacementRules.healthy(true, true));
        assertFalse(PlacementRules.healthy(true, false));
        assertFalse(PlacementRules.healthy(false, true));
        assertFalse(PlacementRules.healthy(null, null));
    }

    @Test public void activePlacementsNeedVerificationWindowAndUniqueRanks() throws Exception {
        String a = "tg://proxy?server=a.example&port=1&secret=00", b = "tg://proxy?server=b.example&port=1&secret=00",
               c = "tg://proxy?server=c.example&port=1&secret=00";
        ListDocument d = ListDocumentParser.parse(("#profile-featured: 2 | 100 | 200 | " + a + "\n#profile-featured: 1 | 100 | 150 | " + b
                + "\n#profile-featured: 3 | 300 | 400 | " + c + "\n").getBytes(StandardCharsets.UTF_8), null);
        assertTrue(PlacementRules.activePlacements(d.entries, false, 120).isEmpty());            // unverified curator
        List<ListDocument.Entry> at120 = PlacementRules.activePlacements(d.entries, true, 120);
        assertEquals(2, at120.size());
        assertEquals("b.example", at120.get(0).link.server);                                    // rank order
        assertEquals(1, PlacementRules.activePlacements(d.entries, true, 160).size());          // b expired at 150
        assertEquals(1, PlacementRules.activePlacements(d.entries, true, 350).size());          // only c
        assertTrue(PlacementRules.activePlacements(d.entries, true, 400).isEmpty());            // until is exclusive
    }
}
