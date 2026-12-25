package org.telegram.utils.network;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PageSizeTest {
    private static final String A = "1 proxy.example:443", B = "0 proxy.example:443";

    private static PageSize chats() {
        return new PageSize(20, 5);
    }

    @Test public void nothingChangesWherePagesCome() {
        PageSize p = chats();
        for (int i = 0; i < 9; i++) assertEquals(100, p.of(100, A));
        assertEquals("a caller may want less", 10, p.of(10, A));
        assertEquals("or more", 500, p.of(500, A));
    }

    /** A connection carries 16 KB; 100 chats are 48, 20 are 10. */
    @Test public void aScreenfulWhereAPageDoesNotCome() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        for (int i = 0; i < 9; i++) assertEquals("not 100 again: that costs 15 s each time", 20, p.of(100, A));
        assertEquals(10, p.of(10, A));
    }

    /** 8 KB: not even that. */
    @Test public void fiveWhereNoneOfThatComes() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        p.late(p.of(100, A), A);
        assertEquals(5, p.of(100, A));
        p.late(5, A);
        assertEquals("the smallest is not given up", 5, p.of(100, A));
        p.late(100, A);
        assertEquals("one from before, late as well: that was known", 5, p.of(100, A));
    }

    @Test public void aSmallPageThatIsLate() {
        PageSize p = chats();
        p.late(p.of(10, A), A); // the archive asks for ten
        assertEquals(5, p.of(100, A));
        assertTrue(p.canShrink(100));
        assertTrue(p.canShrink(6));
        assertFalse(p.canShrink(5));
    }

    @Test public void late() {
        PageSize p = chats();
        assertTrue(p.isLate(100, 15_000, 8_192, 1));
        assertFalse("it may still come", p.isLate(100, 14_999, 90_000, 3));
        assertFalse("an outage: nothing arrives", p.isLate(100, 600_000, 8_191, 9));
        assertFalse("GPRS: the connection holds, and the page takes its time", p.isLate(100, 60_000, 300_000, 0));
        assertFalse("there is no smaller one", p.isLate(5, 600_000, 900_000, 9));
    }

    /** Another network, or another proxy: nothing learned holds, and what was asked for before says nothing. */
    @Test public void anotherPath() {
        PageSize p = chats();
        p.late(p.of(100, A), A);
        assertEquals(100, p.of(100, B));
        p.late(100, A);
        assertEquals(100, p.of(100, B));
        p.late(100, B);
        assertEquals(20, p.of(100, B));
        assertEquals("back again: from the start", 100, p.of(100, A));
    }
}
