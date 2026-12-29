package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class ProxyListCardTest {

    private static final String URL = "https://raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/subscription/fast.txt";
    private static final String ENC = "https%3A%2F%2Fraw.githubusercontent.com%2F0xRadikal%2FFree-Telegram-Proxy%2Fmain%2Fsubscription%2Ffast.txt";

    @Test public void theCardIsForTheFirstListLinkWithAUrlSource() {
        String secret = "dd000000000000000000000000000000a1";
        ProxyListLink l = ProxyListCard.cardLink(Arrays.asList(
                "https://example.com/page",                                         // not a list link
                "tg://proxy?server=1.2.3.4&port=443&secret=" + secret,              // a proxy, not a list
                "tg://proxy?server=1.2.3.4&port=443&secret=" + secret + "&list=" + ENC, // a proxy that names its list
                "https://t.me/proxy?list=https%3A%2F%2Ft.me%2FRaydikalx",           // a channel source: E1, stays a link
                "tg://proxy?list=https%3A%2F%2Ft.me%2F%2BAbC_1",                    // an invite source: E13
                "https://t.me/proxylist?url=" + ENC,                                // R176: @proxylist's link, not a list
                "t.me/proxy?list=" + ENC + "&name=Raydikalx%20Fast",                // found in the text, without a scheme
                "tg://proxy?list=https%3A%2F%2Fexample.org%2Fother.txt"));
        assertEquals(URL, l.value);
        assertEquals("Raydikalx Fast", l.name);
        assertEquals(ProxyListLink.Source.URL, l.source);
        assertEquals("https://example.org/other.txt",
                ProxyListCard.cardLink(Collections.singletonList("tg://proxy?list=https%3A%2F%2Fexample.org%2Fother.txt")).value);
        assertEquals(URL, ProxyListCard.cardLink(Collections.singletonList("TG:PROXY?list=" + ENC)).value);
        assertNull("parameter names are case-sensitive, as Android reads them",
                ProxyListCard.cardLink(Collections.singletonList("tg://proxy?LIST=" + ENC)));
        assertNull(ProxyListCard.cardLink(Arrays.asList("tg://proxy?list=http%3A%2F%2Fexample.org%2Fa.txt", null)));
        assertNull(ProxyListCard.cardLink(null));
        assertNull(ProxyListCard.cardLink(Collections.singletonList("https://t.me/proxys?list=" + ENC)));
        assertNull(ProxyListCard.cardLink(Collections.singletonList("https://t.me/proxylist?url=" + ENC)));
    }

    @Test public void aListLinkThatCarriesAProxyGetsACard() {
        String secret = "dd000000000000000000000000000000a1";
        ProxyListLink l = ProxyListCard.cardLink(Collections.singletonList(
                "https://t.me/proxy?list=" + ENC + "&name=Raydikalx%20Fast&server=1.2.3.4&port=443&secret=" + secret));
        assertEquals(URL, l.value);
        assertEquals("Raydikalx Fast", l.name);
        assertEquals("1.2.3.4", l.proxy.server);
        assertNull("with the server first it is a proxy, which gets no card", ProxyListCard.cardLink(Collections.singletonList(
                "https://t.me/proxy?server=1.2.3.4&port=443&secret=" + secret + "&list=" + ENC + "&name=NL")));
    }

    @Test public void aLinkWithoutSchemeIsReadAsHttpsAlsoWithAnAddressInIt() {
        // REVIEW R179: the list's address written as it is (not encoded) has "://" in it, yet the link has no scheme.
        ProxyListLink l = ProxyListCard.cardLink(Collections.singletonList("t.me/proxy?list=https://example.org/a.txt"));
        assertEquals("https://example.org/a.txt", l.value);
        assertTrue(ProxyListCard.hasScheme("tg:proxy?list=x"));
        assertTrue(ProxyListCard.hasScheme("HTTPS://t.me/proxy"));
        assertFalse(ProxyListCard.hasScheme("t.me/proxy?list=https://example.org/a.txt"));
        assertFalse(ProxyListCard.hasScheme("telegram.me/proxy?list=x"));
        assertFalse(ProxyListCard.hasScheme(":x"));
        assertFalse(ProxyListCard.hasScheme("1tg:proxy"));
        assertFalse(ProxyListCard.hasScheme(""));
    }

    @Test public void onlyTextWithListInItIsParsed() {
        assertTrue(ProxyListCard.mayBeListLink("https://t.me/proxy?LIST=x"));
        assertTrue(ProxyListCard.mayBeListLink("list="));
        assertFalse(ProxyListCard.mayBeListLink("https://t.me/proxy?server=1.2.3.4"));
        assertFalse(ProxyListCard.mayBeListLink("https://t.me/proxylist?url=x"));
        assertFalse(ProxyListCard.mayBeListLink("list"));
        assertFalse(ProxyListCard.mayBeListLink(null));
    }

    @Test public void theTitleIsTheLinksNameElseTheHost() {
        assertEquals("Raydikalx Fast", ProxyListCard.title(ProxyListLink.parse("tg://proxy?list=" + ENC + "&name=Raydikalx%20Fast")));
        assertEquals("raw.githubusercontent.com", ProxyListCard.title(ProxyListLink.parse("tg://proxy?list=" + ENC)));
        assertEquals("raw.githubusercontent.com", ProxyListCard.title(ProxyListLink.parse("tg://proxy?list=" + ENC + "&name=%E2%80%AE%20")));
        assertNull(ProxyListCard.title(null));
        assertEquals("example.org", ProxyListCard.host("https://EXAMPLE.org:8443/a?b=c"));
        assertEquals("[2001:db8::1]", ProxyListCard.host("https://[2001:DB8::1]:8443/list.txt"));
        assertNull(ProxyListCard.host("not a url"));
    }

    @Test public void thePostersEvidenceIsTheUsernameTheListNames() {
        ProxyListCard.Poster p = new ProxyListCard.Poster("Raydikalx", Arrays.asList("Raydikalx", "raydikalx", "RaydikalxProxy", "bad name", null));
        assertEquals(Arrays.asList("Raydikalx", "RaydikalxProxy"), p.usernames);
        assertEquals("Raydikalx", p.username());
        assertEquals("raydikalxproxy", p.evidenceFor("raydikalxproxy")); // the list's spelling, of a second username
        assertTrue(p.confirms("RAYDIKALX"));
        assertTrue(p.confirms("raydikalxproxy"));
        assertEquals("Raydikalx", p.evidenceFor("SomeoneElse"));
        assertFalse(p.confirms("SomeoneElse"));
        assertFalse(p.confirms(null));
        assertEquals("Raydikalx", p.evidenceFor(null));

        ProxyListCard.Poster noUsername = new ProxyListCard.Poster("Private channel", null);
        assertNull(noUsername.username());
        assertNull(noUsername.evidenceFor("Raydikalx"));
        assertFalse(noUsername.confirms("Raydikalx"));
    }

    @Test public void aCardsEvidenceVerifiesTheCuratorByPost() {
        ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "L";
        l.sourceType = "url";
        l.sourceValue = URL;
        l.providerChannel = "RaydikalxProxy";
        CuratorCheck.applyResult(l, "RaydikalxProxy", URL, null, 1_000L); // checked: not verified
        assertFalse(CuratorCheck.isDue(l, 2_000L));

        ProxyListCard.Poster p = new ProxyListCard.Poster("Raydikalx", Arrays.asList("Raydikalx", "raydikalxproxy"));
        assertTrue(CuratorCheck.notePostedBy(l, p.evidenceFor(l.providerChannel)));
        assertEquals("RaydikalxProxy", l.curatorPostedBy);
        assertTrue("new evidence: checked again at once", CuratorCheck.isDue(l, 2_000L));
        assertEquals(CuratorBinding.BY_POST, CuratorBinding.reason(l.providerChannel, "RaydikalxProxy", l.curatorPostedBy, null, null, URL));

        CuratorCheck.applyResult(l, "RaydikalxProxy", URL, CuratorBinding.BY_POST, 3_000L);
        assertFalse("the same evidence again changes nothing", CuratorCheck.notePostedBy(l, "raydikalxPROXY"));
        assertFalse(CuratorCheck.isDue(l, 4_000L));
        assertFalse("another channel's card keeps the list's own evidence", CuratorCheck.notePostedBy(l, "Reposter"));
        assertEquals("RaydikalxProxy", l.curatorPostedBy);
        assertFalse(CuratorCheck.isDue(l, 4_000L));
        assertFalse(CuratorCheck.notePostedBy(l, null));
        assertFalse(CuratorCheck.notePostedBy(null, "Raydikalx"));
    }

    @Test public void evidenceThatDoesNotMatchTheListGivesWayToEvidenceThatDoes() {
        ListsState.ListInfo l = new ListsState.ListInfo();
        l.sourceType = "url";
        l.sourceValue = URL;
        l.providerChannel = "Raydikalx";
        assertTrue(CuratorCheck.notePostedBy(l, "Reposter"));
        assertEquals("Reposter", l.curatorPostedBy);
        l.curatorCheckedAt = 5_000L;
        assertFalse("the same channel in other letters is the same evidence", CuratorCheck.notePostedBy(l, "REPOSTER"));
        assertEquals("Reposter", l.curatorPostedBy);
        assertEquals("not checked again for it", 5_000L, l.curatorCheckedAt);
        assertNull(CuratorBinding.reason("Raydikalx", "Raydikalx", l.curatorPostedBy, null, null, URL));
        assertTrue(CuratorCheck.notePostedBy(l, "raydikalx"));
        assertEquals("raydikalx", l.curatorPostedBy);
        assertEquals(CuratorBinding.BY_POST, CuratorBinding.reason("Raydikalx", "Raydikalx", l.curatorPostedBy, null, null, URL));
        l.providerChannel = null; // a list that names no channel keeps the last evidence until a card names one
        assertTrue(CuratorCheck.notePostedBy(l, "Other"));
    }
}
