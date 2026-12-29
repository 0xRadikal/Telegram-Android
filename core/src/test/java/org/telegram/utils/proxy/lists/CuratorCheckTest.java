package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CuratorCheckTest {

    private static final long NOW = 1_796_515_200_000L;
    private static final String URL = "https://raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/subscription/fast.txt";

    private static ListsState.ListInfo list(String channel) {
        ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "L";
        l.sourceType = "url";
        l.sourceValue = URL;
        l.providerChannel = channel;
        return l;
    }

    @Test public void aListThatNamesNoChannelShowsNothingAndIsNeverChecked() {
        ListsState.ListInfo l = list(null);
        assertEquals(CuratorCheck.Shown.NONE, CuratorCheck.shown(l));
        assertFalse(CuratorCheck.isDue(l, NOW));
        assertEquals(CuratorCheck.Shown.NONE, CuratorCheck.shown(null));
    }

    @Test public void aChannelIsAClaimUntilACheckVerifiesIt() {
        ListsState.ListInfo l = list("Raydikalx");
        assertEquals(CuratorCheck.Shown.CLAIMED, CuratorCheck.shown(l));   // before login, or before the first check
        assertTrue(CuratorCheck.isDue(l, NOW));
        CuratorCheck.applyResult(l, "Raydikalx", URL, CuratorBinding.BY_ABOUT, NOW);
        assertEquals(CuratorCheck.Shown.VERIFIED, CuratorCheck.shown(l));
        assertEquals(NOW, l.verifiedAt);
        assertEquals("about", l.curatorVerifiedBy);
        assertFalse(CuratorCheck.isDue(l, NOW + CuratorCheck.RECHECK_MS - 1));
        assertTrue(CuratorCheck.isDue(l, NOW + CuratorCheck.RECHECK_MS));      // once a day
        CuratorCheck.applyResult(l, "Raydikalx", URL, null, NOW + CuratorCheck.RECHECK_MS);
        assertEquals(CuratorCheck.Shown.CLAIMED, CuratorCheck.shown(l));      // the channel dropped the link
        assertNull(l.curatorVerifiedBy);
        assertEquals(NOW, l.verifiedAt);                                       // when it was last verified
    }

    @Test public void anotherChannelOrLinkIsCheckedAgainAndShownAsAClaim() {
        ListsState.ListInfo l = list("Raydikalx");
        CuratorCheck.applyResult(l, "raydikalx", URL, CuratorBinding.BY_POST, NOW);
        assertEquals(CuratorCheck.Shown.VERIFIED, CuratorCheck.shown(l));   // usernames are case-insensitive
        l.providerChannel = "Someone";                                       // the list now names another channel
        assertEquals(CuratorCheck.Shown.CLAIMED, CuratorCheck.shown(l));
        assertTrue(CuratorCheck.isDue(l, NOW + 1));
        l.providerChannel = "Raydikalx";
        l.sourceValue = URL + "?v=2";                                        // Edit List gave it another link
        assertEquals(CuratorCheck.Shown.CLAIMED, CuratorCheck.shown(l));
        assertTrue(CuratorCheck.isDue(l, NOW + 1));
    }

    @Test public void aCheckThatCouldNotFinishKeepsTheVerdictAndIsTriedAgainSooner() {
        ListsState.ListInfo l = list("Raydikalx");
        CuratorCheck.applyResult(l, "Raydikalx", URL, CuratorBinding.BY_PINNED, NOW);
        CuratorCheck.applyFailure(l, "Raydikalx", URL, NOW + CuratorCheck.RECHECK_MS);
        assertEquals(CuratorCheck.Shown.VERIFIED, CuratorCheck.shown(l));   // no network revokes nothing
        assertFalse(CuratorCheck.isDue(l, NOW + CuratorCheck.RECHECK_MS + CuratorCheck.RETRY_MS - 1));
        assertTrue(CuratorCheck.isDue(l, NOW + CuratorCheck.RECHECK_MS + CuratorCheck.RETRY_MS));
        // A failure about another channel leaves no verdict for it.
        l.providerChannel = "Someone";
        CuratorCheck.applyFailure(l, "Someone", URL, NOW + 2 * CuratorCheck.RECHECK_MS);
        assertEquals(CuratorCheck.Shown.CLAIMED, CuratorCheck.shown(l));
        assertFalse(l.curatorVerified);
        assertTrue(CuratorCheck.isDue(l, NOW + 2 * CuratorCheck.RECHECK_MS + CuratorCheck.RETRY_MS));
    }

    @Test public void onlyListsWithALinkAreCheckedAndAClockSetBackChecksAgain() {
        ListsState.ListInfo own = list("Raydikalx");
        own.sourceType = "none";                                             // a list of one's own: nothing to confirm
        assertFalse(CuratorCheck.isDue(own, NOW));
        ListsState.ListInfo l = list("Raydikalx");
        CuratorCheck.applyResult(l, "Raydikalx", URL, null, NOW);
        assertFalse(CuratorCheck.isDue(l, NOW + 1000));
        assertTrue(CuratorCheck.isDue(l, NOW - 1000));
    }
}
