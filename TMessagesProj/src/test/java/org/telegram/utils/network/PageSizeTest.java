package org.telegram.utils.network;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PageSizeTest {
    private static final String A = "1 proxy.example:443", B = "0 proxy.example:443";
    private static final int KB = 1024;

    private static PageSize chats() {
        return new PageSize(100, 10);
    }

    /** The connection was lost with this page on its way: is it asked for again, and how many then? */
    private static int lost(PageSize p, PageSize.Page page, long bytes, long cut) {
        p.lost(bytes);
        return p.lost(page, bytes, cut, false) ? p.of(100, false, A).rows : 0;
    }

    @Test public void asTelegramDoes() {
        PageSize p = chats();
        assertEquals("the first page of an empty list is a small one", 10, p.of(100, true, A).rows);
        for (int i = 0; i < 5; i++) {
            PageSize.Page page = p.of(100, false, A);
            assertEquals(100, page.rows);
            p.arrived(page);
        }
        assertEquals("a caller may want less", 7, p.of(7, true, A).rows);
        assertEquals("but not more", 100, p.of(500, false, A).rows);
    }

    /** Iran: 50 to 140 KB a connection, and the page comes over the second or third. */
    @Test public void whatFitsWaitsForItsTurn() {
        PageSize p = chats();
        PageSize.Page page = p.of(100, false, A);
        for (int i = 0; i < 11; i++) {
            if (i % 2 == 0) assertEquals("others went first", 0, lost(p, page, 60 * KB, 0));
            assertEquals("it was cut, and would have fitted alone", 0, lost(p, page, 80 * KB, 51 * KB));
            if (i % 3 == 0) assertEquals("the connection had little to carry", 0, lost(p, page, 33 * KB, 0));
            assertEquals("or nothing: an outage", 0, lost(p, page, 7 * KB, 0));
        }
        assertEquals(100, p.of(100, false, A).rows);
        assertEquals("a dozen times: with what comes beside it, it does not fit, by a hair", 50, lost(p, page, 80 * KB, 51 * KB));
    }

    /** The server sends it first over every connection, in one packet with other answers: nobody knows that the connection ended in the middle of it. */
    @Test public void nobodyKnowsWhatWasOnItsWay() {
        PageSize p = chats();
        PageSize.Page page = p.of(100, false, A);
        assertEquals("others may have gone first", 0, lost(p, page, 39 * KB, 0));
        assertEquals("100 chats weigh 49 KB at least, and no connection has carried that", 39, lost(p, page, 39 * KB, 0));
        page = p.of(100, false, A);
        assertEquals(39, page.rows);
        for (int i = 0; i < 11; i++) assertEquals("these would fit", 0, lost(p, page, 39 * KB, 0));
        assertEquals("a dozen connections did not bring them", 19, lost(p, page, 39 * KB, 0));

        p = chats();
        page = p.of(100, false, A);
        assertEquals(0, lost(p, page, 80 * KB, 0));
        for (int i = 0; i < 7; i++) assertEquals("one has carried more: these may have had little to bring", 0, lost(p, page, 39 * KB, 0));
        assertEquals("not one of the last eight has", 39, lost(p, page, 39 * KB, 0));
    }

    /** tgnet's own connection sees from its first bytes which answer comes: if it says nothing, the page had not begun. */
    @Test public void whoKnowsIsBelieved() {
        PageSize p = chats();
        PageSize.Page page = p.of(100, false, A);
        for (int i = 0; i < 50; i++) {
            p.lost(39 * KB);
            assertFalse("others went first", p.lost(page, 39 * KB, 0, true));
        }
        p.lost(39 * KB);
        assertTrue("and what it says counts", p.lost(page, 39 * KB, 51 * KB, true));
        assertEquals(38, p.of(100, false, A).rows);
    }

    @Test public void anOutageSaysNothing() {
        PageSize p = chats();
        PageSize.Page page = p.of(100, false, A);
        for (int i = 0; i < 9; i++) assertEquals(0, lost(p, page, 7 * KB, 0));
        assertEquals(100, p.of(100, false, A).rows);
    }

    /** 40 KB: the client says how long the page is. */
    @Test public void tooLong() {
        PageSize p = chats();
        assertEquals("half of what the connection had carried", 39, lost(p, p.of(100, false, A), 40 * KB, 51 * KB));
        PageSize heavy = chats();
        assertEquals("144 KB for 100 of them", 14, lost(heavy, heavy.of(100, false, A), 40 * KB, 144_000));
    }

    @Test public void moreWhereThereIsRoom() {
        PageSize p = chats();
        assertEquals("two thirds of 90 KB", 64, lost(p, p.of(100, false, A), 90 * KB, 96_000));
        assertEquals("the one that carried most counts, not the last", 64, lostNow(p, 20 * KB));
        for (int i = 0; i < 8; i++) p.lost(30 * KB);
        assertEquals("nor one of long ago", 16, p.of(100, false, A).rows);
    }

    /** Emulator run 52396260756: 24 KB, and the first loss was told as 46. The page of 24 that followed one of 12 came once, and never again. */
    @Test public void twoThatWereCountedAsOne() {
        PageSize p = chats();
        assertEquals("nobody knows better yet", 47, lost(p, p.of(100, false, A), 46 * KB, 96_000 / 2));
        assertEquals("both cannot be right", 24, lostNow(p, 24 * KB));
        assertEquals(24, lostNow(p, 24 * KB));
        PageSize q = chats();
        lost(q, q.of(100, false, A), 100 * KB, 101 * KB);
        assertEquals("this one had little to carry", 66, lostNow(q, 44 * KB));
        assertEquals("they carry more or less", 59, lostNow(q, 90 * KB));
        assertEquals(65, lostNow(q, 99 * KB));
    }

    private static int lostNow(PageSize p, long bytes) {
        p.lost(bytes);
        return p.of(100, false, A).rows;
    }

    /** 16 KB: the engine cannot say what was on its way. */
    @Test public void aGuess() {
        PageSize p = chats();
        PageSize.Page page = p.of(100, false, A);
        assertEquals("a page of 50 KB at least, and 16 KB came", 16, lost(p, page, 16 * KB, 0));
        page = p.of(100, false, A);
        assertEquals(0, lost(p, page, 16 * KB, 0));
        assertEquals(0, lost(p, page, 16 * KB, 0));
        assertEquals("three times in vain: they must be heavier", 8, lost(p, page, 16 * KB, 0));
        page = p.of(100, false, A);
        for (int i = 0; i < 2; i++) assertEquals(0, lost(p, page, 16 * KB, 0));
        assertEquals(4, lost(p, page, 16 * KB, 0));
        PageSize q = chats();
        page = q.of(60, false, A);
        assertEquals("30 KB at least, and 24 came: once may be chance", 0, lost(q, page, 24 * KB, 0));
        assertEquals(24, lost(q, page, 24 * KB, 0));
    }

    /** It fits alone, but the pinned chats come again before it each time. */
    @Test public void notBesideOthers() {
        PageSize p = chats();
        PageSize.Page page = p.of(10, false, A);
        assertEquals(0, lost(p, page, 20 * KB, 14_600));
        assertEquals(0, lost(p, page, 20 * KB, 14_600));
        assertEquals(5, lost(p, page, 20 * KB, 14_600));
        page = p.of(100, false, A);
        assertEquals(5, page.rows);
        p.arrived(page);
        assertEquals("and a little more each time one has come", 7, p.of(100, false, A).rows);
    }

    @Test public void itGrowsWithWhatHasCome() {
        PageSize p = chats();
        lost(p, p.of(100, false, A), 16 * KB, 0);
        int came = 0, last = 0;
        for (int i = 0; i < 12; i++) {
            PageSize.Page page = p.of(100, false, A);
            assertTrue(page.rows >= last);
            p.arrived(page);
            came += page.rows;
            last = page.rows;
        }
        assertEquals("over one connection that lasts: it is as before", 100, last);
        p.lost(16 * KB);
        assertEquals("until it is lost", 16, p.of(100, false, A).rows);
    }

    @Test public void oneIsTheLeast() {
        PageSize p = chats();
        PageSize.Page page = p.of(100, false, A);
        for (int i = 0; i < 60; i++) if (lost(p, page, 9 * KB, 0) > 0) page = p.of(100, false, A);
        assertEquals(1, page.rows);
        for (int i = 0; i < 9; i++) assertEquals("there is no smaller one", 0, lost(p, page, 9 * KB, 20_000));
    }

    /** Another network, or another proxy: nothing learned holds, and what was asked for before says nothing. */
    @Test public void anotherPath() {
        PageSize p = chats();
        PageSize.Page page = p.of(100, false, A);
        assertEquals(16, lost(p, page, 16 * KB, 0));
        assertEquals(100, p.of(100, false, B).rows);
        assertFalse(p.lost(page, 16 * KB, 0, false));
        p.arrived(page);
        assertEquals(100, p.of(100, false, B).rows);
        assertEquals("back again: from the start", 100, p.of(100, false, A).rows);
    }
}
