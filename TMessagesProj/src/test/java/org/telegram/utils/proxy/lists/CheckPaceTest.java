package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

/** REVIEW R189: fewer checks at once on a link that cannot carry eight, and never because proxies are dead. */
public class CheckPaceTest {
    private static final long S = 1000;

    /** Eight checks started at {@code start} that all end in silence at the engine's 10 s. */
    private static void silentRound(CheckPace p, long start) {
        for (int i = 0; i < 8; i++) p.finished(start, start + 10 * S, false);
    }

    @Test public void aNetworkThatCarriesThemRunsEight() {
        CheckPace p = new CheckPace(8);
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
        p.finished(0, 700, true);
        p.finished(0, 5_999, true);   // slow, but not near the limit
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
    }

    @Test public void anAnswerNearTheLimitHalvesThePaceDownToTwo() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true);
        assertEquals(4, p.limit());
        p.finished(1_000, 8_000, true); // started before the cut: it ran among eight, and says nothing about four
        assertEquals(4, p.limit());
        p.finished(8_000, 15_000, true);
        assertEquals(2, p.limit());
        p.finished(15_000, 24_000, true);
        assertEquals("never under two", 2, p.limit());
    }

    @Test public void answersWithRoomToSpareAddOneEachUpToFullSpeed() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true);
        p.finished(6_000, 9_001, true);  // over 3 s: the pace is right
        assertEquals(4, p.limit());
        p.finished(9_000, 12_000, true);
        assertEquals(5, p.limit());
        for (int i = 0; i < 9; i++) p.finished(20 * S, 22 * S, true);
        assertEquals(8, p.limit());
    }

    @Test public void aQuickAnswerProvesTheLinkForNinetySeconds() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true);
        assertEquals(4, p.limit());
        p.finished(6_000, 7_500, true);
        assertEquals("full speed at once", 8, p.limit());
        silentRound(p, 87_499);          // ends 89,999 ms after the quick answer
        assertEquals("a list full of blocked proxies keeps its speed", 8, p.limit());
        p.finished(87_500, 97_499, true); // a throttled proxy answers after 10 s: its own slowness
        assertEquals(8, p.limit());
        p.finished(97_500, 107_500, false);
        assertEquals("90 s later silence counts again", 7, p.limit());
        CheckPace q = new CheckPace(8);
        q.finished(0, 1_501, true);      // just not quick: proves nothing
        q.finished(2_000, 12_000, false);
        assertEquals(7, q.limit());
    }

    @Test public void aSlowAnswerCutsAgainOnceTheProofIsOld() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 1_000, true);
        p.finished(84_999, 90_999, true); // 89,999 ms after it
        assertEquals(8, p.limit());
        p.finished(85_000, 91_000, true);
        assertEquals(4, p.limit());
    }

    @Test public void silenceGivesItsPlacesBackOneByOne() {
        CheckPace p = new CheckPace(8);
        int[] want = {7, 6, 5, 4, 3, 2, 2, 2};
        for (int w : want) {
            p.finished(0, 10_000, false);
            assertEquals("a round that times out all at once must not start the next at the old pace", w, p.limit());
        }
        assertEquals("nothing has answered yet: how long would be too long?", Long.MAX_VALUE, p.patienceMs());
    }

    @Test public void silenceBesideAnAnswerOrARefusalIsADeadProxy() {
        CheckPace p = new CheckPace(8);
        p.finished(5_000, 9_000, true);   // another check answered while this one waited
        p.finished(9_000, 19_000, false); // and even in the same millisecond
        assertEquals(8, p.limit());
        p.finished(9_001, 19_001, false);
        assertEquals(7, p.limit());
        CheckPace q = new CheckPace(8);
        q.finished(0, 8_999, false);      // ended before the engine's limit: refused or reset, no silence
        assertEquals(8, q.limit());
        q.finished(0, 9_000, false);
        assertEquals(7, q.limit());
    }

    @Test public void theAnswerThatEndsASilenceKeepsThePaceItCameAt() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(10_000, 15_000, true);
        assertEquals("two at once got an answer where eight did not", 2, p.limit());
        p.finished(15_000, 18_000, true);
        assertEquals(3, p.limit());
        p.finished(18_001, 28_001, false); // silent, and nothing else answered since: one place back
        assertEquals(2, p.limit());
    }

    @Test public void fortySecondsOfSilenceAtTwoAreNotOurLoad() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);                 // down to two at 10 s, the trial starts
        p.finished(30_000, 49_999, false);
        assertEquals(2, p.limit());
        p.finished(40_000, 50_000, false);
        assertEquals("dead proxies, or no network: full speed", 8, p.limit());
        silentRound(p, 50_000);
        silentRound(p, 60_000);
        assertEquals("and it stays, until something answers", 8, p.limit());
        p.finished(70_000, 74_000, true);
        assertEquals(8, p.limit());
        p.finished(74_001, 84_001, false);
        assertEquals("then silence counts again", 7, p.limit());
    }

    @Test public void theTrialStartsAgainAfterAnAnswer() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(35_000, 45_000, true);  // an answer inside the trial ends it
        p.finished(45_001, 55_001, false);
        assertEquals("55 s after the first silence, but 0 s into the new trial", 2, p.limit());
        p.finished(85_000, 95_001, false);
        assertEquals(8, p.limit());
    }

    @Test public void aReducedPaceStopsCountingWhatIsSilentForTooLong() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true);        // four at once
        assertEquals("no answer at this pace yet", Long.MAX_VALUE, p.patienceMs());
        p.finished(6_000, 11_000, true);   // answers take 5 s here
        assertEquals(7_500, p.patienceMs());
        p.finished(11_000, 14_500, true);  // 3.5 s: the slowest lately fades to 4 s
        assertEquals("never under 6 s", 6_000, p.patienceMs());
        p.finished(14_500, 20_499, true);
        assertEquals(8_998, p.patienceMs());
    }

    @Test public void aListThatCameQuicklyProvesTheLinkToo() {
        CheckPace p = new CheckPace(8);
        p.linkIsQuick(5_000);
        silentRound(p, 84_999);            // ends 89,999 ms later
        assertEquals(8, p.limit());
        silentRound(p, 85_000);
        assertEquals(2, p.limit());
    }

    @Test public void anotherNetworkStartsAfresh() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(10_000, 15_000, true);
        assertEquals(2, p.limit());
        p.reset();
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
        CheckPace q = new CheckPace(8);
        q.linkIsQuick(1_000);
        q.reset();                         // Wi-Fi was quick; mobile data has yet to show it
        q.finished(1_001, 11_001, false);
        assertEquals(7, q.limit());
    }

    @Test public void atLeastTwoAtOnce() {
        assertEquals(2, new CheckPace(2).limit());
        try {
            new CheckPace(1);
            fail("one at once is no pace to lower");
        } catch (IllegalArgumentException expected) {
        }
    }
}
