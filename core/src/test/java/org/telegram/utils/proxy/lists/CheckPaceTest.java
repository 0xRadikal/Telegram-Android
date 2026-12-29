package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/** REVIEW R189: fewer checks at once on a link that cannot carry eight, and never because proxies are dead. */
public class CheckPaceTest {
    private static final boolean PLAIN = false, FAKE_TLS = true;

    /** Eight plain checks started at {@code start} that all end in silence at the engine's 10 s. */
    /** What the proxy did the last time: it had never been asked, was silent; or it had answered. */
    private static final boolean NEW = false, WORKED = true;

    private static void silentRound(CheckPace p, long start) {
        for (int i = 0; i < 8; i++) p.finished(start, start + 10_000, false, PLAIN, NEW);
    }

    @Test public void aNetworkThatCarriesThemRunsEight() {
        CheckPace p = new CheckPace(8);
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
        p.finished(0, 700, true, PLAIN, NEW);
        p.finished(200_000, 205_999, true, PLAIN, NEW);     // slow, but not near the limit
        p.finished(200_000, 207_999, true, FAKE_TLS, NEW);
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
    }

    @Test public void anAnswerNearTheLimitHalvesThePaceDownToTwo() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN, NEW);
        assertEquals(4, p.limit());
        p.finished(1_000, 8_000, true, PLAIN, NEW); // started before the cut: it ran among eight, and says nothing about four
        assertEquals(4, p.limit());
        p.finished(8_000, 15_000, true, PLAIN, NEW);
        assertEquals(2, p.limit());
        p.finished(15_000, 24_000, true, PLAIN, NEW);
        assertEquals("never under two", 2, p.limit());
    }

    @Test public void aFakeTlsAnswerMayTakeLonger() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 7_999, true, FAKE_TLS, NEW);  // two exchanges and the certificates: 5 to 6.6 s even alone on GPRS
        assertEquals(8, p.limit());
        p.finished(0, 8_000, true, FAKE_TLS, NEW);
        assertEquals(4, p.limit());
        for (int i = 0; i < 3; i++) p.finished(8_000, 13_000, true, FAKE_TLS, NEW);
        assertEquals("5 s is fast for one", 5, p.limit());
        for (int i = 0; i < 4; i++) p.finished(13_000, 18_001, true, FAKE_TLS, NEW);
        assertEquals(5, p.limit());
    }

    @Test public void everySecondAnswerWithRoomToSpareAddsOneUpToFullSpeed() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN, NEW);
        p.finished(6_000, 9_001, true, PLAIN, NEW);  // over 3 s: the pace is right
        p.finished(6_000, 9_001, true, PLAIN, NEW);
        assertEquals(4, p.limit());
        p.finished(9_000, 12_000, true, PLAIN, NEW);
        assertEquals(4, p.limit());
        p.finished(9_000, 12_000, true, PLAIN, NEW);
        assertEquals(5, p.limit());
        for (int i = 0; i < 20; i++) p.finished(20_000, 22_000, true, PLAIN, NEW);
        assertEquals(8, p.limit());
        p.finished(30_000, 40_000, false, PLAIN, NEW);
        assertEquals("and no reserve beyond it", 7, p.limit());
    }

    @Test public void anAnswerBesideDeadProxiesAddsNothing() {
        // Simulator, "dead-proxies-on-a-slow-link": answers that had the link to themselves raised the pace to six, and
        // then eight working proxies, waiting for their second try, got it together: five ran out of time again.
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN, NEW);                // four at once
        for (int i = 0; i < 6; i++) p.finished(10_000 + 4_000 * i, 12_900 + 4_000 * i, true, PLAIN, NEW);
        assertEquals("one answer at a time, whatever else runs: nothing shows that five would fit", 4, p.limit());
        p.finished(40_000, 42_000, true, PLAIN, NEW);
        p.finished(40_000, 42_500, true, PLAIN, NEW);
        assertEquals(4, p.limit());
        p.finished(40_000, 42_900, true, PLAIN, NEW);          // the third within its time: four at once were used but for one
        p.finished(40_000, 43_000, true, PLAIN, NEW);
        assertEquals(5, p.limit());
        p.finished(43_000, 45_000, true, PLAIN, NEW);          // what answered before it started did not share the link with it
        p.finished(43_000, 45_500, true, PLAIN, NEW);
        p.finished(43_000, 45_900, true, PLAIN, NEW);
        assertEquals(5, p.limit());
        p.finished(43_000, 46_000, true, PLAIN, NEW);
        p.finished(43_001, 46_001, true, PLAIN, NEW);
        assertEquals(6, p.limit());
    }

    @Test public void aFakeTlsAnswerWeighsTwoThere() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN, NEW);                // four at once
        p.finished(6_000, 9_500, true, FAKE_TLS, NEW);         // two of them
        p.finished(6_500, 9_500, true, PLAIN, NEW);            // and one: used but for one
        p.finished(6_500, 9_500, true, PLAIN, NEW);
        assertEquals(5, p.limit());
        p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN, NEW);                // four at once
        p.finished(8_000, 10_500, true, PLAIN, NEW);
        p.finished(10_000, 14_900, true, FAKE_TLS, NEW);       // it shared the link with the answer 4.4 s before its own
        p.finished(10_001, 14_901, true, FAKE_TLS, NEW);
        assertEquals(5, p.limit());
    }

    @Test public void afterSlowAnswersOneQuickOneMayBeLuck() { // REVIEW R250, emulator run 52429535885: EDGE, and another app that loads something
        CheckPace p = new CheckPace(8);
        for (int i = 0; i < 4; i++) p.finished(i, 3_500 + i, true, PLAIN, NEW);
        p.finished(5, 6_005, true, PLAIN, NEW);
        assertEquals("a slow one halves the pace", 4, p.limit());
        p.finished(7_000, 8_000, true, PLAIN, NEW);
        assertEquals("one quick one among six", 4, p.limit());
        assertFalse(p.isQuick(8_000));
        for (int i = 1; i < 4; i++) p.finished(7_000 + i, 8_000 + i, true, PLAIN, NEW);
        assertFalse("four of nine: the first is forgotten, four of eight are half", p.limit() == 4 && !p.isQuick(8_003));
        assertEquals(8, p.limit());
        CheckPace q = new CheckPace(8);
        for (int i = 0; i < 5; i++) q.finished(i, 6_000 + i, true, PLAIN, NEW);
        assertTrue(q.limit() < 8);
        final long end = 6_000 + CheckPace.TRUST_MS;
        q.finished(end - 1_001, end - 1, true, PLAIN, NEW);
        assertFalse("not until three minutes after the slow one", q.isQuick(end - 1));
        q.finished(end - 1_000, end, true, PLAIN, NEW);
        assertTrue("then it is another time", q.isQuick(end));
        CheckPace d = new CheckPace(8);
        silentRound(d, 0);
        assertTrue(d.limit() < 8);
        d.finished(10_000, 11_000, true, PLAIN, NEW);
        assertEquals("silence is no slowness: one quick one is enough", 8, d.limit());
    }

    @Test public void aQuickAnswerProvesTheLinkForThreeMinutes() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN, NEW);
        assertEquals(4, p.limit());
        p.finished(6_300, 7_501, true, PLAIN, NEW);
        assertEquals("1.2 s are quick, and no more: a single check on EDGE takes 1.4 s (R250)", 4, p.limit());
        p.finished(6_300, 7_500, true, PLAIN, NEW);
        assertEquals("full speed at once", 8, p.limit());
        silentRound(p, 177_499);                 // ends 179,999 ms after the quick answer
        assertEquals("a list full of blocked proxies keeps its speed", 8, p.limit());
        p.finished(177_500, 187_499, true, PLAIN, NEW); // a throttled proxy answers after 10 s: its own slowness
        assertEquals(8, p.limit());
        p.finished(187_500, 197_500, false, PLAIN, NEW);
        assertEquals("three minutes later silence counts again", 7, p.limit());
        CheckPace q = new CheckPace(8);
        q.finished(0, 1_501, true, PLAIN, NEW);      // just not quick: proves nothing
        q.finished(2_000, 12_000, false, PLAIN, NEW);
        assertEquals(7, q.limit());
    }

    @Test public void aSlowAnswerCutsAgainOnceTheProofIsOld() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 1_000, true, PLAIN, NEW);
        p.finished(174_999, 180_999, true, PLAIN, NEW); // 179,999 ms after it
        assertEquals(8, p.limit());
        p.finished(175_000, 181_000, true, PLAIN, NEW);
        assertEquals(4, p.limit());
    }

    @Test public void silenceGivesItsPlacesBackOneByOne() {
        CheckPace p = new CheckPace(8);
        int[] want = {7, 6, 5, 4, 3, 2, 2, 2};
        for (int w : want) {
            p.finished(0, 10_000, false, PLAIN, NEW);
            assertEquals("a round that times out all at once must not start the next at the old pace", w, p.limit());
        }
        assertEquals("nothing has answered yet: how long would be too long?", Long.MAX_VALUE, p.patienceMs());
    }

    @Test public void silenceBesideAnAnswerOrARefusalIsADeadProxy() {
        CheckPace p = new CheckPace(8);
        p.finished(5_000, 9_000, true, PLAIN, NEW);   // another check answered while this one waited
        p.finished(9_000, 19_000, false, PLAIN, NEW); // and even in the same millisecond
        assertEquals(8, p.limit());
        p.finished(9_001, 19_001, false, FAKE_TLS, NEW);
        assertEquals(7, p.limit());
        CheckPace q = new CheckPace(8);
        q.finished(0, 8_999, false, PLAIN, NEW);      // ended before the engine's limit: refused or reset, no silence
        assertEquals(8, q.limit());
        q.finished(0, 9_000, false, PLAIN, NEW);
        assertEquals(7, q.limit());
    }

    @Test public void theAnswerThatEndsASilenceKeepsThePaceItCameAt() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(10_000, 15_000, true, PLAIN, NEW);
        assertEquals("two at once got an answer where eight did not", 2, p.limit());
        p.finished(15_000, 18_000, true, PLAIN, NEW);
        p.finished(15_000, 18_000, true, PLAIN, NEW);
        assertEquals(3, p.limit());
        p.finished(18_001, 28_001, false, PLAIN, NEW); // silent, and nothing else answered since: one place back
        assertEquals(2, p.limit());
    }

    @Test public void fortySecondsOfSilenceAtTwoAreNotOurLoad() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);                 // down to two at 10 s, the trial starts
        p.finished(30_000, 49_999, false, PLAIN, NEW);
        assertEquals(2, p.limit());
        p.finished(40_000, 50_000, false, PLAIN, NEW);
        assertEquals("dead proxies, or no network: full speed", 8, p.limit());
        silentRound(p, 50_000);
        silentRound(p, 60_000);
        assertEquals("and it stays, until something answers", 8, p.limit());
        p.finished(70_000, 74_000, true, PLAIN, NEW);
        assertEquals(8, p.limit());
        p.finished(74_001, 84_001, false, PLAIN, NEW);
        assertEquals("then silence counts again", 7, p.limit());
    }

    @Test public void aLinkThatAnsweredSlowlyGetsTwiceTheTrial() {
        // Model: on a link a little slower than GPRS, a row of dead proxies ended the trial, and at eight at once nothing
        // answered again: nearly every working proxy was called Unavailable.
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(35_000, 45_000, true, FAKE_TLS, NEW);  // an answer inside the trial ends it
        p.finished(45_001, 55_001, false, PLAIN, NEW);
        assertEquals("55 s after the first silence, but 0 s into the new trial", 2, p.limit());
        p.finished(85_002, 95_002, false, PLAIN, NEW);
        assertEquals("it has answered, slowly: 40 s of silence are not enough", 2, p.limit());
        p.finished(125_000, 135_000, false, PLAIN, NEW);
        assertEquals(2, p.limit());
        p.finished(125_001, 135_001, false, PLAIN, NEW);
        assertEquals("80 s are", 8, p.limit());
        p.finished(140_000, 141_200, true, PLAIN, NEW);   // quick: a fast link after all
        silentRound(p, 325_000);
        assertEquals(2, p.limit());
        p.finished(365_000, 375_000, false, PLAIN, NEW);
        assertEquals("then 40 s are enough again", 8, p.limit());
    }

    @Test public void aReducedPaceStopsCountingWhatIsSilentForTooLong() {
        CheckPace p = new CheckPace(8);
        p.finished(0, 6_000, true, PLAIN, NEW);        // four at once
        assertEquals("no answer at this pace yet", Long.MAX_VALUE, p.patienceMs());
        p.finished(6_000, 13_500, true, FAKE_TLS, NEW);
        assertEquals("a fake-TLS answer says nothing about plain ones", Long.MAX_VALUE, p.patienceMs());
        p.finished(6_000, 11_000, true, PLAIN, NEW);   // plain answers take 5 s here
        assertEquals(7_500, p.patienceMs());
        p.finished(11_000, 14_500, true, PLAIN, NEW);  // 3.5 s: the slowest lately fades to 4 s
        assertEquals("never under 6 s", 6_000, p.patienceMs());
        p.finished(14_500, 17_600, true, PLAIN, NEW);  // 3.1 s: 3.2 s, which would give 4.8 s
        assertEquals(6_000, p.patienceMs());
        p.finished(17_600, 23_599, true, PLAIN, NEW);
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
        p.finished(191_001, 201_001, false, PLAIN, NEW);
        assertEquals("long after, silence counts from the start again", 7, p.limit());

        CheckPace q = new CheckPace(8);
        q.finished(0, 7_000, true, PLAIN, NEW);
        assertEquals(4, q.limit());        // a slow answer
        q.linkIsQuick(8_000);
        assertEquals(8, q.limit());
        silentRound(q, 200_000);
        assertEquals(2, q.limit());
        q.finished(240_000, 250_000, false, PLAIN, NEW);
        assertEquals("nor does it remember that the link had answered slowly: 40 s", 8, q.limit());
    }

    @Test public void anotherNetworkStartsAfresh() {
        CheckPace p = new CheckPace(8);
        silentRound(p, 0);
        p.finished(10_000, 15_000, true, PLAIN, NEW);
        assertEquals(2, p.limit());
        p.reset();
        assertEquals(8, p.limit());
        assertEquals(Long.MAX_VALUE, p.patienceMs());
        silentRound(p, 20_000);
        p.finished(60_000, 70_000, false, PLAIN, NEW);
        assertEquals("nor does it remember that the other one answered slowly: 40 s", 8, p.limit());
        CheckPace q = new CheckPace(8);
        q.linkIsQuick(1_000);
        q.reset();                         // Wi-Fi was quick; mobile data has yet to show it
        q.finished(1_001, 11_001, false, PLAIN, NEW);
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

    @Test public void fourThatHadWorkedPutTheProofInDoubt() { // REVIEW R210: quick a moment ago, and now GPRS
        CheckPace p = new CheckPace(8);
        p.finished(0, 700, true, PLAIN, NEW);
        for (int i = 0; i < 3; i++) p.finished(1_000, 11_000, false, PLAIN, WORKED);
        assertFalse("three may be a coincidence", p.inDoubt());
        p.finished(1_000, 11_000, false, PLAIN, WORKED);
        assertTrue(p.inDoubt());
        for (int i = 0; i < 4; i++) p.finished(1_000, 11_000, false, PLAIN, WORKED);
        assertEquals("until it is known better, all goes on", 8, p.limit());
        assertTrue(p.isQuick(11_000));
        p.disprove();
        assertFalse(p.isQuick(11_000));
        assertFalse(p.inDoubt());
        for (int i = 0; i < 8; i++) p.finished(11_000, 21_000, false, PLAIN, NEW);
        assertEquals("from here on every silence counts", 2, p.limit());
        p.finished(31_000, 40_999, false, PLAIN, NEW);
        assertEquals("the trial is a short one", 2, p.limit());
        p.finished(31_000, 41_000, false, PLAIN, NEW);
        assertEquals("nobody answers two at once either: it is not our load", 8, p.limit());
    }

    @Test public void theProofIsRenewed() { // REVIEW R210: they have been blocked, and the link is as quick as before
        CheckPace p = new CheckPace(8);
        p.finished(0, 700, true, PLAIN, NEW);
        for (int i = 0; i < 4; i++) p.finished(1_000, 11_000, false, PLAIN, WORKED);
        p.linkIsQuick(11_300);
        assertFalse(p.inDoubt());
        p.disprove();
        assertTrue("there was nothing to disprove any more", p.isQuick(11_300 + CheckPace.TRUST_MS - 1));
        for (int i = 0; i < 3; i++) p.finished(11_400, 21_400, false, PLAIN, WORKED);
        assertFalse("and it is counted from there", p.inDoubt());
        p.finished(11_400, 21_400, false, PLAIN, WORKED);
        assertTrue(p.inDoubt());
        p.reset();
        assertFalse("another network", p.inDoubt());
    }

    @Test public void silenceThatWasToBeExpectedProvesNothing() { // REVIEW R210
        CheckPace p = new CheckPace(8);
        p.finished(0, 700, true, PLAIN, NEW);
        for (int i = 0; i < 3; i++) p.finished(1_000, 11_000, false, PLAIN, WORKED);
        for (int i = 0; i < 40; i++) p.finished(11_000, 21_000, false, PLAIN, NEW);  // a new list, or dead ones
        assertEquals(8, p.limit());
        assertFalse(p.inDoubt());
        p.linkIsQuick(25_000);
        for (int i = 0; i < 9; i++) p.finished(24_000, 34_000, false, PLAIN, WORKED);
        assertFalse("the link was quick while they ran", p.inDoubt());
        for (int i = 0; i < 3; i++) p.finished(26_000, 36_000, false, PLAIN, WORKED);
        assertFalse("it is counted from the last proof", p.inDoubt());
        for (int i = 0; i < 9; i++) p.finished(300_000, 310_000, false, PLAIN, WORKED);
        assertFalse("without a proof there is nothing to doubt", p.inDoubt());
    }

    @Test public void lateAnswersAreSignsAsWell() { // REVIEW R210, run 51471417858: on GPRS a few answers came between the silences
        CheckPace p = new CheckPace(8);
        p.finished(0, 700, true, PLAIN, NEW);
        p.finished(1_000, 11_000, false, PLAIN, WORKED);
        p.finished(5_000, 11_500, true, PLAIN, WORKED);                               // 6.5 s
        p.finished(5_000, 12_999, true, FAKE_TLS, WORKED);                            // 7.999 s, not much for one
        p.finished(8_000, 13_999, true, PLAIN, WORKED);                               // 5.999 s
        p.finished(11_000, 14_500, true, PLAIN, WORKED);
        p.finished(6_000, 14_600, true, FAKE_TLS, NEW);                               // 8.6 s
        assertFalse("three signs, whatever else has answered", p.inDoubt());
        p.finished(9_000, 19_000, false, PLAIN, WORKED);
        assertTrue("the fourth", p.inDoubt());
        p.finished(18_300, 19_500, true, PLAIN, WORKED);
        assertFalse("a quick answer settles it", p.inDoubt());
    }

    @Test public void afterAnAnswerTheTrialHasItsUsualLength() { // REVIEW R210
        CheckPace p = new CheckPace(8);
        p.linkIsQuick(0);
        for (int i = 0; i < 8; i++) p.finished(1_000, 11_000, false, PLAIN, WORKED);
        p.disprove();
        p.finished(11_000, 15_000, true, PLAIN, NEW);                                 // the link carries something, slowly
        for (int i = 0; i < 8; i++) p.finished(15_500, 25_500, false, PLAIN, NEW);
        assertEquals(2, p.limit());
        p.finished(80_000, 105_499, false, PLAIN, NEW);
        assertEquals("80 s, as for any link that has answered slowly", 2, p.limit());
        p.finished(80_000, 105_500, false, PLAIN, NEW);
        assertEquals(8, p.limit());
        p.linkIsQuick(200_000);
        for (int i = 0; i < 8; i++) p.finished(201_000, 211_000, false, PLAIN, WORKED);
        p.disprove();
        p.reset();                                                                    // Wi-Fi: nobody has proven anything there
        silentRound(p, 212_000);
        p.finished(232_000, 261_999, false, PLAIN, NEW);
        assertEquals("40 s, as on any other network", 2, p.limit());
        p.finished(232_000, 262_000, false, PLAIN, NEW);
        assertEquals(8, p.limit());
    }

    /** Half of the last eight: one lucky answer on EDGE does not show that the link carries more. REVIEW R252 */
    @Test public void itStaysQuickOnlyIfMostAnswersAre() {
        CheckPace p = new CheckPace(8);
        assertFalse("nothing has proven it", p.staysQuick(0));
        p.linkIsQuick(0);
        assertTrue("a list that came quickly has, until somebody answers slowly", p.staysQuick(1));
        p.finished(100, 1_000, true, PLAIN, NEW);
        assertTrue(p.staysQuick(1_000));
        p.finished(100, 3_000, true, PLAIN, NEW);
        assertTrue("one and one", p.staysQuick(3_000));
        p.finished(100, 4_000, true, PLAIN, NEW);
        assertFalse("one quick, two slow", p.staysQuick(4_000));
        assertTrue(p.isQuick(4_000));
        for (int i = 0; i < 8; i++) p.finished(5_000, 5_900, true, PLAIN, NEW);
        assertTrue("only the last eight count", p.staysQuick(5_900));
        for (int i = 0; i < 4; i++) p.finished(6_000, 8_000, true, PLAIN, NEW);
        assertTrue(p.staysQuick(8_000));
        p.finished(6_000, 8_100, true, PLAIN, NEW);
        assertFalse(p.staysQuick(8_100));
        p.reset();
        p.linkIsQuick(9_000);
        assertTrue("another network", p.staysQuick(9_000));
        assertFalse("and not for ever", p.staysQuick(9_000 + CheckPace.TRUST_MS));
    }
}
