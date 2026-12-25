package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class HostBookTest {

    private static final int WIFI = 1, MOBILE = 0;
    private static final long M = 60_000L, DAY = 24 * 60 * M, T = 1_800_000_000_000L;
    private static final String H = "proxy.example.org";
    private static final String A = "198.51.100.1", B = "198.51.100.2", C = "198.51.100.3", D = "203.0.113.4", LIE = "10.10.34.35";

    private static List<String> l(String... s) {
        return Arrays.asList(s);
    }

    @Test public void namesAndAddresses() {
        assertTrue(HostBook.isName("proxy.example.org"));
        assertTrue(HostBook.isName("a"));
        assertTrue(HostBook.isName("1.2.3"));                  // no address, so DNS has to say
        assertFalse(HostBook.isName("198.51.100.1"));
        assertFalse(HostBook.isName("2001:db8::1"));
        assertFalse(HostBook.isName(""));
        assertFalse(HostBook.isName(null));
    }

    /** On a slow link the addresses start 4 s apart, and a check of 10.5 s is over before the turn of the last ones. */
    @Test public void whoHadNoTurnYetIsNext() {
        HostBook b = new HostBook();
        b.named(H, l(B, A, C, D), true, T);
        b.inVain(H, B, WIFI);
        b.inVain(H, A, WIFI);
        assertEquals(l(C, D, B, A), b.order(H, WIFI, T + 1));
        assertEquals("another network has another order", l(B, A, C, D), b.order(H, MOBILE, T + 1));
        b.inVain(H, C, WIFI);
        b.inVain(H, D, WIFI);
        assertEquals("each has had its turn: the likely one first again", l(B, A, C, D), b.order(H, WIFI, T + 2));
        b.inVain(H, B, WIFI);
        assertEquals("all of them are counted", l(A, C, D, B), b.order(H, WIFI, T + 2));
        b.worked(H, C, WIFI, T + 3);
        assertEquals("an answer: from the start", l(C, B, A, D), b.order(H, WIFI, T + 4));
        b.inVain("nobody.example.org", A, WIFI);
        b.inVain(H, "198.51.100.77", WIFI);
        assertEquals(l(C, B, A, D), b.order(H, WIFI, T + 4));
    }

    /** The network may have been down: the one that has worked keeps its place, and the others take turns behind it. */
    @Test public void whatWorkedStaysFirst() {
        HostBook b = new HostBook();
        b.named(H, l(B, A, C, D), true, T);
        b.worked(H, A, WIFI, T + 1);
        b.worked(H, D, WIFI, T + 2);
        b.inVain(H, D, WIFI);
        b.inVain(H, A, WIFI);
        b.inVain(H, B, WIFI);
        assertEquals(l(D, C, A, B), b.order(H, WIFI, T + 3));
        b.failed(H, C, WIFI, T + 4);
        assertEquals("one that was silent while another answered is last, however seldom it was asked", l(D, A, B, C), b.order(H, WIFI, T + 5));
    }

    @Test public void theOrderOfDnsUntilSomethingIsKnown() {
        HostBook b = new HostBook();
        assertTrue(b.order(H, WIFI, T).isEmpty());
        assertTrue(b.named(H, l(B, A, C), true, T));
        assertEquals(l(B, A, C), b.order(H, WIFI, T));
        assertFalse(b.named(H, l(B, A, C), true, T + 1));
        assertEquals(l(B, A, C), b.order("Proxy.Example.ORG.", WIFI, T)); // DNS knows no case
    }

    /** Measured from Iran: on some networks one address of four answers, on others all four. */
    @Test public void theOneThatWorkedHereComesFirstOnThisNetwork() {
        HostBook b = new HostBook();
        b.named(H, l(A, B, C, D), true, T);
        b.failed(H, A, WIFI, T + 1);
        b.worked(H, B, WIFI, T + 2);
        assertEquals(l(B, C, D, A), b.order(H, WIFI, T + 3));
        assertEquals("another network: B is known to be a proxy, A has not failed there", l(B, A, C, D), b.order(H, MOBILE, T + 3));
        b.worked(H, D, WIFI, T + 4);
        assertEquals("the latest success first", l(D, B, C, A), b.order(H, WIFI, T + 5));
        b.failed(H, D, WIFI, T + 6);
        assertEquals("blocked since: last, though it worked", l(B, C, A, D), b.order(H, WIFI, T + 7));
        assertEquals("the oldest failure first among those", l(A, D), b.order(H, WIFI, T + 7).subList(2, 4));
        assertEquals("a failure is forgotten after half an hour", D, b.order(H, WIFI, T + 6 + HostBook.FAILED_MS).get(0));
        assertEquals("not a moment before", l(B, C, A, D), b.order(H, WIFI, T + HostBook.FAILED_MS));
    }

    /** A filter's DNS answers with an address of a local network; secure DNS has the right one. */
    @Test public void aLieDoesNotReplaceWhatIsKnown() {
        HostBook b = new HostBook();
        assertTrue(b.named(H, l(LIE), false, T));
        assertEquals("nobody else has spoken: it may be a proxy in the user's own network", l(LIE), b.order(H, WIFI, T));
        assertTrue(b.named(H, l(A), true, T + 1));
        assertEquals(l(A), b.order(H, WIFI, T + 1));
        assertFalse(b.named(H, l(LIE), false, T + 2));
        assertEquals(l(A), b.order(H, WIFI, T + 2));
        assertTrue("a lie next to a right answer", new HostBook().named(H, l(LIE, B), false, T));
        HostBook c = new HostBook();
        c.named(H, l(LIE, B), false, T);
        assertEquals(l(B), c.order(H, WIFI, T));
    }

    @Test public void aLieIsNoReasonNotToAskAgain() {
        HostBook b = new HostBook();
        b.named(H, l(A), true, T);
        b.named(H, l(LIE), false, T + HostBook.FRESH_MS);
        assertFalse(b.isFresh(H, false, T + HostBook.FRESH_MS));
    }

    @Test public void secureAnswersComeBeforeTheNetworks() {
        HostBook b = new HostBook();
        b.named(H, l(A), false, T);
        b.named(H, l(B), true, T + 1);
        assertEquals(l(B, A), b.order(H, WIFI, T + 2));
        b.named(H, l(A), true, T + 3);
        assertEquals("both say so now", l(A, B), b.order(H, WIFI, T + 4));
    }

    @Test public void freshFor5Minutes() {
        HostBook b = new HostBook();
        assertFalse(b.isFresh(H, false, T));
        b.named(H, l(A), false, T);
        assertTrue(b.isFresh(H, false, T + HostBook.FRESH_MS - 1));
        assertFalse(b.isFresh(H, false, T + HostBook.FRESH_MS));
        assertFalse("secure DNS has not answered yet", b.isFresh(H, true, T));
        b.named(H, l(A), true, T + 1);
        assertTrue(b.isFresh(H, true, T + 1));
        assertFalse("the clock was set back", b.isFresh(H, true, T - DAY));
    }

    @Test public void noAnswerChangesNothing() {
        HostBook b = new HostBook();
        b.named(H, l(A), true, T);
        assertFalse(b.named(H, Collections.<String>emptyList(), true, T + 10 * M));
        assertFalse(b.named(H, l("nonsense", "1.2.3", "300.1.1.1", ""), true, T + 10 * M));
        assertEquals(l(A), b.order(H, WIFI, T + 10 * M));
        assertFalse(b.isFresh(H, true, T + 10 * M));
    }

    /** DNS may forget an address, or be the one that is wrong: what worked is kept for a week, what only was named is not. */
    @Test public void addressesThatDnsNoLongerNames() {
        HostBook b = new HostBook();
        b.named(H, l(A, B), true, T);
        b.worked(H, B, WIFI, T + 1);
        b.named(H, l(C), true, T + 1 * M);
        assertEquals("answers of the same minutes add up: each names a part", l(B, A, C), b.order(H, WIFI, T + 1 * M));
        b.named(H, l(C), true, T + HostBook.FRESH_MS + 1);
        assertEquals(l(B, C), b.order(H, WIFI, T + HostBook.FRESH_MS + 1));
        b.named(H, l(C), true, T + HostBook.KEPT_MS + 1);
        assertEquals("a week to the moment", l(B, C), b.order(H, WIFI, T + HostBook.KEPT_MS + 1));
        b.named(H, l(C), true, T + HostBook.KEPT_MS + 2);
        assertEquals(l(C), b.order(H, WIFI, T + HostBook.KEPT_MS + 2));
    }

    @Test public void atMostTenAddressesAndTheOnesThatWorkedStay() {
        HostBook b = new HostBook();
        b.named(H, l(A), true, T);
        b.worked(H, A, WIFI, T);
        for (int i = 0; i < 30; i++) b.named(H, l("203.0.113." + i), true, T + 1 + i);
        assertEquals(HostBook.MAX_ADDRESSES, b.order(H, WIFI, T + 40).size());
        assertEquals(A, b.order(H, WIFI, T + 40).get(0));
        assertTrue("the newest answer is in", b.order(H, WIFI, T + 40).contains("203.0.113.29"));
    }

    @Test public void theLeastUsedHostGoesFirst() {
        HostBook b = new HostBook();
        for (int i = 0; i < HostBook.MAX_HOSTS; i++) b.named("h" + i + ".example.org", l(A), true, T + i);
        b.order("h0.example.org", WIFI, T); // used
        b.named("one.more.example.org", l(B), true, T);
        assertEquals(HostBook.MAX_HOSTS, b.size());
        assertEquals(l(A), b.order("h0.example.org", WIFI, T));
        assertTrue(b.order("h1.example.org", WIFI, T).isEmpty());
    }

    /** For a day when no DNS answers: only what has worked, and for a week. */
    @Test public void savedAndRead() {
        HostBook b = new HostBook();
        b.named(H, l(A, B, C), true, T);
        b.worked(H, B, WIFI, T + 1);
        b.worked(H, B, MOBILE, T + 2);
        b.worked(H, C, MOBILE, T + 3);
        b.named("only.named.example.org", l(D), true, T);
        b.named("v6.example.org", l("2001:db8:1::1"), true, T);
        b.worked("v6.example.org", "2001:db8:1::1", WIFI, T + 4);
        HostBook r = HostBook.load(b.save(), T + 5);
        assertEquals(2, r.size());
        assertEquals(l(B, C), r.order(H, WIFI, T + 5));
        assertEquals(l(C, B), r.order(H, MOBILE, T + 5));
        assertEquals(l("2001:db8:1::1"), r.order("v6.example.org", WIFI, T + 5));
        assertFalse("DNS is asked all the same", r.isFresh(H, false, T + 5));
        assertEquals("only what is young enough", 0, HostBook.load(b.save(), T + 4 + HostBook.KEPT_MS + 1).size());
        assertEquals("", new HostBook().save());
    }

    @Test public void brokenLinesAreLeftOut() {
        assertEquals(0, HostBook.load(null, T).size());
        assertEquals(0, HostBook.load("", T).size());
        final List<String> bad = new ArrayList<>(l("x", H, H + " " + A, H + " " + A + " 1", H + " " + A + " 1 soon", H + " " + A + " one " + T, H + " nonsense 1 " + T,
                H + " " + A + " 1 0", H + " " + A + " 1 -5", H + " " + A + " 1 " + (T + DAY), A + " " + B + " 1 " + T, H + " " + A + " 1 " + T + " " + B));
        for (String s : bad) assertEquals(s, 0, HostBook.load(s, T).size());
        final HostBook b = HostBook.load(bad.get(3) + "\n" + H + " " + A + " 1 " + T + "\n\n", T);
        assertEquals(l(A), b.order(H, WIFI, T));
    }

    @Test public void unknownHostsAndAddressesAreIgnored() {
        HostBook b = new HostBook();
        b.worked(H, A, WIFI, T);
        b.failed(H, A, WIFI, T);
        assertEquals(0, b.size());
        b.named(H, l(A), true, T);
        b.worked(H, B, WIFI, T);
        b.failed(H, B, WIFI, T);
        assertEquals(l(A), b.order(H, WIFI, T));
    }
}
