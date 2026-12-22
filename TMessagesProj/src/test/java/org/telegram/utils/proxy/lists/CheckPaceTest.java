package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

/** REVIEW R189: fewer checks at once on a link that cannot carry eight, and never because proxies are dead. */
public class CheckPaceTest {
    private static final boolean PLAIN = false, FAKE_TLS = true;

    /** Eight plain checks started at {@code start} that all end in silence at the engine's 10 s. */
    private static void silentRound(CheckPace p, long start) {
        for (int i = 0; i < 8; i++) p.finished(start, start + 10_000, false, PLAIN);
    }

    @Test public void aNetworkThatCarriesThemRunsEight() {
        CheckPace p = new CheckPace(8);
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
        p.finished(0, 700, true, PLAIN);
        p.finished(200_000, 205_999, true, PLAIN);     // slow, but not near the limit
        p.finished(200_000, 207_999, true, FAKE_TLS);
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
    }

    @Test public void anAnswerNearTheLimitHalvesThePaceDownToTwo() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN);
        assertEquals(4, p.limit());
        p.finished(1_000, 8_000, true, PLAIN); // started before the cut: it ran among eight, and says nothing about four
        assertEquals(4, p.limit());
        p.finished(8_000, 15_000, true, PLAIN);
        assertEquals(2, p.limit());
        p.finished(15_000, 24_000, true, PLAIN);
        assertEquals("never under two", 2, p.limit());
    }

    @Test public void aFakeTlsAnswerMayTakeLonger() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 7_999, true, FAKE_TLS);  // two exchanges and the certificates: 5 to 6.6 s even alone on GPRS
        assertEquals(8, p.limit());
        p.finished(0, 8_000, true, FAKE_TLS);
        assertEquals(4, p.limit());
        for (int i = 0; i < 3; i++) p.finished(8_000, 13_000, true, FAKE_TLS);
        assertEquals("5 s is fast for one", 5, p.limit());
        for (int i = 0; i < 4; i++) p.finished(13_000, 18_001, true, FAKE_TLS);
        assertEquals(5, p.limit());
    }

    @Test public void everySecondAnswerWithRoomToSpareAddsOneUpToFullSpeed() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN);
        p.finished(6_000, 9_001, true, PLAIN);  // over 3 s: the pace is right
        p.finished(6_000, 9_001, true, PLAIN);
        assertEquals(4, p.limit());
        p.finished(9_000, 12_000, true, PLAIN);
        assertEquals(4, p.limit());
        p.finished(9_000, 12_000, true, PLAIN);
        assertEquals(5, p.limit());
        for (int i = 0; i < 20; i++) p.finished(20_000, 22_000, true, PLAIN);
        assertEquals(8, p.limit());
        p.finished(30_000, 40_000, false, PLAIN);
        assertEquals("and no reserve beyond it", 7, p.limit());
    }

    @Test public void anAnswerBesideDeadProxiesAddsNothing() {
        // Simulator, "dead-proxies-on-a-slow-link": answers that had the link to themselves raised the pace to six, and
        // then eight working proxies, waiting for their second try, got it together: five ran out of time again.
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN);                // four at once
        for (int i = 0; i < 6; i++) p.finished(10_000 + 4_000 * i, 12_900 + 4_000 * i, true, PLAIN);
        assertEquals("one answer at a time, whatever else runs: nothing shows that five would fit", 4, p.limit());
        p.finished(40_000, 42_000, true, PLAIN);
        p.finished(40_000, 42_500, true, PLAIN);
        assertEquals(4, p.limit());
        p.finished(40_000, 42_900, true, PLAIN);          // the third within its time: four at once were used but for one
        p.finished(40_000, 43_000, true, PLAIN);
        assertEquals(5, p.limit());
        p.finished(43_000, 45_000, true, PLAIN);          // what answered before it started did not share the link with it
        p.finished(43_000, 45_500, true, PLAIN);
        p.finished(43_000, 45_900, true, PLAIN);
        assertEquals(5, p.limit());
        p.finished(43_000, 46_000, true, PLAIN);
        p.finished(43_001, 46_001, true, PLAIN);
        assertEquals(6, p.limit());
    }

    @Test public void aFakeTlsAnswerWeighsTwoThere() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN);                // four at once
        p.finished(6_000, 9_500, true, FAKE_TLS);         // two of them
        p.finished(6_500, 9_500, true, PLAIN);            // and one: used but for one
        p.finished(6_500, 9_500, true, PLAIN);
        assertEquals(5, p.limit());
        p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN);                // four at once
        p.finished(8_000, 10_500, true, PLAIN);
        p.finished(10_000, 14_900, true, FAKE_TLS);       // it shared the link with the answer 4.4 s before its own
        p.finished(10_001, 14_901, true, FAKE_TLS);
        assertEquals(5, p.limit());
    }

    @Test public void aQuickAnswerProvesTheLinkForThreeMinutes() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN);
        assertEquals(4, p.limit());
        p.finished(6_000, 7_500, true, PLAIN);
        assertEquals("full speed at once", 8, p.limit());
        silentRound(p, 177_499);                 // ends 179,999 ms after the quick answer
        assertEquals("a list full of blocked proxies keeps its speed", 8, p.limit());
        p.finished(177_500, 187_499, true, PLAIN); // a throttled proxy answers after 10 s: its own slowness
        assertEquals(8, p.limit());
        p.finished(187_500, 197_500, false, PLAIN);
        assertEquals("three minutes later silence counts again", 7, p.limit());
        CheckPace q = new CheckPace(8);
        q.finished(0, 1_501, true, PLAIN);      // just not quick: proves nothing
        q.finished(2_000, 12_000, false, PLAIN);
        assertEquals(7, q.limit());
    }

    @Test public void aSlowAnswerCutsAgainOnceTheProofIsOld() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 1_000, true, PLAIN);
        p.finished(174_999, 180_999, true, PLAIN); // 179,999 ms after it
        assertEquals(8, p.limit());
        p.finished(175_000, 181_000, true, PLAIN);
        assertEquals(4, p.limit());
    }

    @Test public void silenceGivesItsPlacesBackOneByOne() {
        CheckPace p = new CheckPace(8);
        int[] want = {7, 6, 5, 4, 3, 2, 2, 2};
        for (int w : want) {
            p.finished(0, 10_000, false, PLAIN);
            assertEquals("a round that times out all at once must not start the next at the old pace", w, p.limit());
        }
        assertEquals("nothing has answered yet: how long would be too long?", Long.MAX_VALUE, p.patienceMs());
    }

    @Test public void silenceBesideAnAnswerOrARefusalIsADeadProxy() {
        CheckPace p = new CheckPace(8);
        p.finished(5_000, 9_000, true, PLAIN);   // another check answered while this one waited
        p.finished(9_000, 19_000, false, PLAIN); // and even in the same millisecond
        assertEquals(8, p.limit());
        p.finished(9_001, 19_001, false, FAKE_TLS);
        assertEquals(7, p.limit());
        CheckPace q = new CheckPace(8);
        q.finished(0, 8_999, false, PLAIN);      // ended before the engine's limit: refused or reset, no silence
        assertEquals(8, q.limit());
        q.finished(0, 9_000, false, PLAIN);
        assertEquals(7, q.limit());
    }

    @Test public void theAnswerThatEndsASilenceKeepsThePaceItCameAt() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(10_000, 15_000, true, PLAIN);
        assertEquals("two at once got an answer where eight did not", 2, p.limit());
        p.finished(15_000, 18_000, true, PLAIN);
        p.finished(15_000, 18_000, true, PLAIN);
        assertEquals(3, p.limit());
        p.finished(18_001, 28_001, false, PLAIN); // silent, and nothing else answered since: one place back
        assertEquals(2, p.limit());
    }

    @Test public void fortySecondsOfSilenceAtTwoAreNotOurLoad() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);                 // down to two at 10 s, the trial starts
        p.finished(30_000, 49_999, false, PLAIN);
        assertEquals(2, p.limit());
        p.finished(40_000, 50_000, false, PLAIN);
        assertEquals("dead proxies, or no network: full speed", 8, p.limit());
        silentRound(p, 50_000);
        silentRound(p, 60_000);
        assertEquals("and it stays, until something answers", 8, p.limit());
        p.finished(70_000, 74_000, true, PLAIN);
        assertEquals(8, p.limit());
        p.finished(74_001, 84_001, false, PLAIN);
        assertEquals("then silence counts again", 7, p.limit());
    }

    @Test public void aLinkThatAnsweredSlowlyGetsTwiceTheTrial() {
        // Model: on a link a little slower than GPRS, a row of dead proxies ended the trial, and at eight at once nothing
        // answered again: nearly every working proxy was called Unavailable.
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(35_000, 45_000, true, FAKE_TLS);  // an answer inside the trial ends it
        p.finished(45_001, 55_001, false, PLAIN);
        assertEquals("55 s after the first silence, but 0 s into the new trial", 2, p.limit());
        p.finished(85_002, 95_002, false, PLAIN);
        assertEquals("it has answered, slowly: 40 s of silence are not enough", 2, p.limit());
        p.finished(125_000, 135_000, false, PLAIN);
        assertEquals(2, p.limit());
        p.finished(125_001, 135_001, false, PLAIN);
        assertEquals("80 s are", 8, p.limit());
        p.finished(140_000, 141_500, true, PLAIN);   // quick: a fast link after all
        silentRound(p, 325_000);
        assertEquals(2, p.limit());
        p.finished(365_000, 375_000, false, PLAIN);
        assertEquals("then 40 s are enough again", 8, p.limit());
    }

    @Test public void aReducedPaceStopsCountingWhatIsSilentForTooLong() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN);        // four at once
        assertEquals("no answer at this pace yet", Long.MAX_VALUE, p.patienceMs());
        p.finished(6_000, 13_500, true, FAKE_TLS);
        assertEquals("a fake-TLS answer says nothing about plain ones", Long.MAX_VALUE, p.patienceMs());
        p.finished(6_000, 11_000, true, PLAIN);   // plain answers take 5 s here
        assertEquals(7_500, p.patienceMs());
        p.finished(11_000, 14_500, true, PLAIN);  // 3.5 s: the slowest lately fades to 4 s
        assertEquals("never under 6 s", 6_000, p.patienceMs());
        p.finished(14_500, 17_600, true, PLAIN);  // 3.1 s: 3.2 s, which would give 4.8 s
        assertEquals(6_000, p.patienceMs());
        p.finished(17_600, 23_599, true, PLAIN);
        assertEquals(8_998, p.patienceMs());
    }

    @Test public void aListThatCameQuicklyProvesTheLinkToo() {
        CheckPace p = new CheckPace(8);
        p.linkIsQuick(5_000);
        silentRound(p, 174_999);           // ends 179,999 ms later
        assertEquals(8, p.limit());
        silentRound(p, 175_000);
        assertEquals(2, p.limit());
    }

    @Test public void aListThatCameQuicklyEndsASlowPace() {
        // REVIEW R198: the proxies in the app are all dead, so its list is updated (R195), and comes at once.
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        assertEquals(2, p.limit());
        p.linkIsQuick(11_000);
        assertEquals("the silence was the proxies' own: the new ones need no slow pace", 8, p.limit());
        p.finished(191_001, 201_001, false, PLAIN);
        assertEquals("long after, silence counts from the start again", 7, p.limit());

        CheckPace q = new CheckPace(8);
        q.finished(0, 7_000, true, PLAIN);
        assertEquals(4, q.limit());        // a slow answer
        q.linkIsQuick(8_000);
        assertEquals(8, q.limit());
        silentRound(q, 200_000);
        assertEquals(2, q.limit());
        q.finished(240_000, 250_000, false, PLAIN);
        assertEquals("nor does it remember that the link had answered slowly: 40 s", 8, q.limit());
    }

    @Test public void anotherNetworkStartsAfresh() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(10_000, 15_000, true, PLAIN);
        assertEquals(2, p.limit());
        p.reset();
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
        silentRound(p, 20_000);
        p.finished(60_000, 70_000, false, PLAIN);
        assertEquals("nor does it remember that the other one answered slowly: 40 s", 8, p.limit());
        CheckPace q = new CheckPace(8);
        q.linkIsQuick(1_000);
        q.reset();                         // Wi-Fi was quick; mobile data has yet to show it
        q.finished(1_001, 11_001, false, PLAIN);
        assertEquals(7, q.limit());
    }

    @Test public void atLeastTwoAtOnce() {
        assertEquals("a fake-TLS check must fit into the lowest pace, or it would never run", CheckPace.MIN, CheckPace.HEAVY);
        assertEquals(2, new CheckPace(2).limit());
        try {
            new CheckPace(1);
            fail("one at once is no pace to lower");
        } catch (IllegalArgumentException expected) {
        }
    }
}
