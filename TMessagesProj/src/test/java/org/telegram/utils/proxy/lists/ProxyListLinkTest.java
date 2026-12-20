package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class ProxyListLinkTest {

    private static final String URL = "https://raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/top100.txt";
    private static final String ENC = QueryParams.encode(URL);
    private static final String SECRET = "dd000000000000000000000000000000a1";

    private static ProxyListLink ref(String r) {
        return ProxyListLink.fromReference(r, null, null);
    }

    @Test public void aListLinkIsAProxyLinkWithAListAndNoServer() {
        for (String prefix : new String[] {"tg://proxy?", "tg:proxy?", "https://t.me/proxy?", "http://t.me/proxy?",
                "https://telegram.me/proxy?", "https://telegram.dog/proxy?", "TG://PROXY?", "https://T.ME/proxy/?"}) {
            ProxyListLink l = ProxyListLink.parse(prefix + "list=" + ENC + "&join=Raydikalx&name=Top");
            assertNotNull(prefix, l);
            assertEquals(ProxyListLink.Source.URL, l.source);
            assertEquals(URL, l.value);
            assertEquals("Top", l.name);
            assertEquals("Raydikalx", l.join);
            assertTrue(prefix, ProxyListLink.isListLink(prefix + "list=" + ENC));
        }
    }

    @Test public void withAServerItIsAProxyThatNamesItsList() {
        String proxy = "tg://proxy?server=1.2.3.4&port=443&secret=" + SECRET + "&list=" + ENC + "&name=NL";
        assertFalse(ProxyListLink.isListLink(proxy));
        assertNull(ProxyListLink.parse(proxy));
        ProxyLink p = ProxyLink.parse(proxy);
        assertNotNull(p);
        assertEquals(URL, p.list);
        assertEquals("NL", p.name);
        // host= is a server too (Android's ProxySettings reads it), and an empty server is no server.
        assertFalse(ProxyListLink.isListLink("tg://proxy?host=1.2.3.4&port=443&secret=" + SECRET + "&list=" + ENC));
        assertEquals(URL, ProxyListLink.parse("tg://proxy?server=&list=" + ENC).value);
        assertEquals(URL, ProxyListLink.parse("tg://proxy?server=%20&list=" + ENC).value);
    }

    @Test public void listReferences() {
        assertEquals(ProxyListLink.Source.URL, ref(URL).source);
        ProxyListLink channel = ref("https://t.me/Raydikalx");
        assertEquals(ProxyListLink.Source.CHANNEL, channel.source);
        assertEquals("Raydikalx", channel.value);
        assertEquals("Raydikalx", ref("https://t.me/s/Raydikalx/").value);   // the channel's web preview
        assertEquals("Raydikalx", ref("http://telegram.me/Raydikalx").value);
        assertEquals("Raydikalx", ref("https://TELEGRAM.DOG/Raydikalx").value);
        ProxyListLink invite = ref("https://t.me/+AbC_1-x");
        assertEquals(ProxyListLink.Source.INVITE, invite.source);
        assertEquals("AbC_1-x", invite.value);
        assertEquals("AbC", ref("https://t.me/joinchat/AbC").value);
        assertEquals(ProxyListLink.Source.INVITE, ref("https://t.me/joinchat/AbC").source);
        // Other Telegram pages are not lists: a post, a boost link, a bad username or hash, no name at all.
        assertNull(ref("https://t.me/Raydikalx/123"));
        assertNull(ref("https://t.me/Raydikalx?boost"));
        assertNull(ref("https://t.me/bad-name"));
        assertNull(ref("https://t.me/+bad hash"));
        assertNull(ref("https://t.me/+"));
        assertNull(ref("https://t.me/"));
        assertNull(ref("https://t.me"));
        // A list document is at an https address without user info that java.net.URI can read.
        assertNull(ref("http://example.com/list.txt"));
        assertNull(ref("https://u:p@example.com/list.txt"));
        assertNull(ref("https://a.b/x|y"));
        assertNotNull(ref("https://a.b/x%7Cy"));
        assertNull(ref("ftp://example.com/l.txt"));
        assertNull(ref("example.com/l.txt"));
        assertNull(ref(""));
        assertNull(ref(null));
    }

    @Test public void aChannelSourceInALink() {
        ProxyListLink c = ProxyListLink.parse("https://t.me/proxy?list=" + QueryParams.encode("https://t.me/Raydikalx")
                + "&join=Other&name=Channel%20list");
        assertEquals(ProxyListLink.Source.CHANNEL, c.source);
        assertEquals("Raydikalx", c.value);
        assertEquals("Channel list", c.name);
        assertNull("join is a hint for open URL lists only", c.join);
        ProxyListLink i = ProxyListLink.parse("tg:proxy?list=" + QueryParams.encode("https://t.me/+AAAAExampleFakeHash0"));
        assertEquals(ProxyListLink.Source.INVITE, i.source);
        // A raw '+' is a space to Android and Desktop: such a link is invalid, not some other channel.
        assertTrue(ProxyListLink.isListLink("tg://proxy?list=https://t.me/+AAAA"));
        assertNull(ProxyListLink.parse("tg://proxy?list=https://t.me/+AAAA"));
    }

    @Test public void anInvalidListIsStillAListLink() {
        // Handled as a list link (the app says the link is invalid), never as a broken proxy.
        assertTrue(ProxyListLink.isListLink("tg://proxy?list=http%3A%2F%2Fa.b%2Fl"));
        assertNull(ProxyListLink.parse("tg://proxy?list=http%3A%2F%2Fa.b%2Fl"));
        assertTrue(ProxyListLink.isListLink("tg://proxy?list="));
        assertNull(ProxyListLink.parse("tg://proxy?list="));
    }

    @Test public void notListLinks() {
        assertFalse(ProxyListLink.isListLink("tg://proxy?server=h&port=1&secret=00"));
        assertFalse(ProxyListLink.isListLink("tg://proxy?url=" + ENC));            // no list
        assertFalse(ProxyListLink.isListLink("tg://proxy?LIST=" + ENC));           // names are case-sensitive
        assertFalse(ProxyListLink.isListLink("tg://socks?list=" + ENC));           // lists use the proxy path
        assertFalse(ProxyListLink.isListLink("https://t.me/proxyx?list=" + ENC));
        assertFalse(ProxyListLink.isListLink("https://example.com/proxy?list=" + ENC));
        assertFalse(ProxyListLink.isListLink(null));
        // R176: the withdrawn form is the link of @proxylist, a username sold on Fragment. Never a list, never a proxy.
        assertNull(ProxyListLink.parse("tg://proxylist?url=" + ENC));
        assertFalse(ProxyListLink.isListLink("https://t.me/proxylist?url=" + ENC));
        assertNull(ProxyListLink.parse("https://t.me/proxylist?url=" + ENC));
        assertNull(ProxyListLink.fromText("https://t.me/proxylist?url=" + ENC));
        assertNull(ProxyLink.parse("https://t.me/proxylist?url=" + ENC));
    }

    @Test public void firstValueWinsAndUnknownParametersAreIgnored() {
        ProxyListLink l = ProxyListLink.parse("tg://proxy?list=" + ENC + "&list="
                + QueryParams.encode("https://other.example/x.txt") + "&foo=bar&channel=Someone");
        assertEquals(URL, l.value);
    }

    @Test public void theLinkToShareReadsBackTheSame() {
        ProxyListLink l = ProxyListLink.ofUrl(URL, "Raydikalx Top #1 & more");
        String https = l.link(true);
        assertEquals("https://t.me/proxy?list=" + ENC + "&name=Raydikalx%20Top%20%231%20%26%20more", https);
        ProxyListLink back = ProxyListLink.parse(https);
        assertEquals(URL, back.value);
        assertEquals("Raydikalx Top #1 & more", back.name);
        assertEquals(l.identity(), back.identity());
        assertTrue(l.link(false).startsWith("tg://proxy?list=" + ENC));
        assertEquals(URL, ProxyListLink.parse(l.link(false)).value);
        // join, then the name last (SPEC §2, sender rule 2).
        assertTrue(ProxyListLink.parse("tg://proxy?list=" + ENC + "&name=N&join=Raydikalx").link(true).endsWith("&join=Raydikalx&name=N"));
        // A channel and an invite are written as their t.me address.
        assertEquals("https://t.me/proxy?list=https%3A%2F%2Ft.me%2FRaydikalx", ref("https://t.me/s/Raydikalx").link(true));
        assertEquals("https://t.me/proxy?list=https%3A%2F%2Ft.me%2F%2BAbC", ref("https://t.me/joinchat/AbC").link(true));
        assertEquals(ProxyListLink.Source.INVITE, ProxyListLink.parse(ref("https://t.me/joinchat/AbC").link(true)).source);
        // No client reads a list link as a proxy: it has no server.
        assertNull(ProxyLink.parse(https));
        assertNull("ofUrl is for the address of a list document", ProxyListLink.ofUrl("https://t.me/Raydikalx", null));
        assertNull(ProxyListLink.ofUrl("http://example.com/l.txt", null));
    }

    @Test public void whatTheUserPastes() {
        assertEquals(URL, ProxyListLink.fromText("  " + URL + " ").value);                    // an address
        assertEquals(URL, ProxyListLink.fromText("https://t.me/proxy?list=" + ENC).value);     // a list link
        assertEquals(URL, ProxyListLink.fromText("tg://proxy?server=1.2.3.4&port=443&secret=" + SECRET + "&list=" + ENC).value);
        assertNull(ProxyListLink.fromText("tg://proxy?server=1.2.3.4&port=443&secret=" + SECRET)); // a proxy alone
        assertEquals(ProxyListLink.Source.CHANNEL, ProxyListLink.fromText("https://t.me/Raydikalx").source);
        assertEquals("Raydikalx", ProxyListLink.fromText("http://t.me/Raydikalx").value);
        assertNull(ProxyListLink.fromText("https://t.me/Raydikalx/123#x"));
        assertNull(ProxyListLink.fromText("http://example.com/l.txt"));
        assertNull(ProxyListLink.fromText("not a link"));
        assertNull(ProxyListLink.fromText(null));
    }

    @Test public void identityNormalization() {
        assertEquals("https://raw.githubusercontent.com/A/B.txt?x=1",
                ProxyListLink.normalizeUrl("HTTPS://Raw.GitHubUserContent.com:443/A/B.txt?x=1#frag"));
        assertEquals("channel:raydikalx", ref("https://t.me/Raydikalx").identity());
        assertEquals("invite:AbC", ref("https://t.me/+AbC").identity());
    }

    @Test public void cardLinksExampleFile() throws Exception {
        List<String> lines = Examples.lines("card-links.example.txt");
        int valid = 0, invalid = 0;
        for (String line : lines) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            assertTrue("each one is a list link: " + line, ProxyListLink.isListLink(line));
            if (ProxyListLink.parse(line) != null) valid++; else invalid++;
            assertNull("a list link is no proxy (it has no server)", ProxyLink.parse(line));
        }
        assertEquals(3, valid);
        assertEquals(1, invalid);
        assertNotNull(ProxyListLink.parse(lines.get(1)).name);
        assertEquals("Raydikalx", ProxyListLink.parse(lines.get(1)).join);
    }
}
