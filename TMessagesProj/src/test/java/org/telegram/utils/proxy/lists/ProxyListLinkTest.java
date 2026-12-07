package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class ProxyListLinkTest {

    @Test public void threeSources() {
        ProxyListLink u = ProxyListLink.parse("tg://proxylist?url=https%3A%2F%2Fraw.githubusercontent.com%2F0xRadikal%2FFree-Telegram-Proxy%2Fmain%2Ftop100.txt&name=Top&join=Raydikalx");
        assertEquals(ProxyListLink.Source.URL, u.source);
        assertEquals("Raydikalx", u.join);
        ProxyListLink c = ProxyListLink.parse("https://t.me/proxylist?channel=Raydikalx");
        assertEquals(ProxyListLink.Source.CHANNEL, c.source);
        ProxyListLink i = ProxyListLink.parse("tg:proxylist?invite=AAAAExampleFakeHash0");
        assertEquals(ProxyListLink.Source.INVITE, i.source);
    }

    @Test public void exactlyOneSource() {
        assertNull(ProxyListLink.parse("tg://proxylist?url=https%3A%2F%2Fa.b%2Fl&channel=x"));
        assertNull(ProxyListLink.parse("tg://proxylist?name=nothing"));
    }

    @Test public void httpsOnlyNoUserinfo() {
        assertNull(ProxyListLink.parse("tg://proxylist?url=http%3A%2F%2Fa.b%2Fl"));
        assertNull(ProxyListLink.parse("tg://proxylist?url=https%3A%2F%2Fu%3Ap%40a.b%2Fl"));
        // java.net.URI cannot parse it, so the list would have no identity: rejected (a '|' in the path).
        assertNull(ProxyListLink.parse("tg://proxylist?url=https%3A%2F%2Fa.b%2Fx%7Cy"));
        assertNotNull(ProxyListLink.parse("tg://proxylist?url=https%3A%2F%2Fa.b%2Fx%257Cy"));
    }

    @Test public void notAProxyLinkAndViceVersa() {
        assertTrue(ProxyListLink.isListLink("https://t.me/proxylist?channel=x"));
        assertNull(ProxyListLink.parse("tg://proxy?server=h&port=1&secret=00"));
        assertNull(ProxyListLink.parse("https://t.me/proxylistx?channel=x"));
        assertNull(ProxyListLink.parse("https://example.com/proxylist?channel=x"));
    }

    @Test public void identityNormalization() {
        assertEquals("https://raw.githubusercontent.com/A/B.txt?x=1",
                ProxyListLink.normalizeUrl("HTTPS://Raw.GitHubUserContent.com:443/A/B.txt?x=1#frag"));
        assertEquals("channel:raydikalx", ProxyListLink.parse("tg://proxylist?channel=Raydikalx").identity());
    }

    @Test public void cardLinksExampleFile() throws Exception {
        List<String> lines = Examples.lines("card-links.example.txt");
        int valid = 0, invalid = 0;
        for (String line : lines) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (ProxyListLink.parse(line) != null) valid++; else invalid++;
            assertNull("prefix trap: list link read as proxy", ProxyLink.parse(line));
        }
        assertEquals(3, valid);
        assertEquals(1, invalid);
        assertNotNull(ProxyListLink.parse(lines.get(1)).name);
    }
}
