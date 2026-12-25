package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ProxyLinkTest {

    @Test public void mtprotoTgLinkWithNameAndChannel() {
        ProxyLink l = ProxyLink.parse("tg://proxy?server=89.124.95.185&port=8443&secret=ee00&name=%F0%9F%87%B3%F0%9F%87%B1%20Amsterdam%20%231&channel=Raydikalx");
        assertNotNull(l);
        assertEquals(ProxyLink.Type.MTPROTO, l.type);
        assertEquals("89.124.95.185", l.server);
        assertEquals(8443, l.port);
        assertEquals("ee00", l.secret);
        assertEquals("🇳🇱 Amsterdam #1", l.name);
        assertEquals("Raydikalx", l.channel);
        assertEquals("mtproto|89.124.95.185|8443|||ee00", l.identity());
    }

    @Test public void metadataIsNotPartOfIdentity() {
        ProxyLink a = ProxyLink.parse("tg://proxy?server=h&port=443&secret=dd11&name=A&channel=x");
        ProxyLink b = ProxyLink.parse("https://t.me/proxy?server=h&port=443&secret=dd11&name=B");
        assertEquals(a.identity(), b.identity());
    }

    @Test public void formsAndHosts() {
        assertNotNull(ProxyLink.parse("tg:proxy?server=h&port=1&secret=00"));
        assertNotNull(ProxyLink.parse("https://telegram.me/socks?server=h&port=1080&user=u&pass=p"));
        assertNotNull(ProxyLink.parse("http://telegram.dog/proxy/?server=h&port=1&secret=00"));
        assertNull(ProxyLink.parse("https://example.com/proxy?server=h&port=1&secret=00"));
    }

    @Test public void exactPathNotPrefix() {
        // The path is matched exactly: "proxylist" (a username, R176) or "proxyfoo" is no proxy link.
        assertNull(ProxyLink.parse("tg://proxylist?url=https%3A%2F%2Fexample.com%2Fl.txt"));
        assertNull(ProxyLink.parse("https://t.me/proxylist?server=h&port=1&secret=00"));
        assertNull(ProxyLink.parse("https://t.me/proxyfoo?server=h&port=1&secret=00"));
        // A list link (a list and no server, SPEC §3) is no proxy.
        assertNull(ProxyLink.parse("tg://proxy?list=https%3A%2F%2Fexample.com%2Fl.txt"));
        assertNull(ProxyLink.parse("https://t.me/proxy?server=&list=https%3A%2F%2Fexample.com%2Fl.txt"));
    }

    @Test public void requiredFieldsAndPortRange() {
        assertNull(ProxyLink.parse("tg://proxy?port=443&secret=00"));          // no server
        assertNull(ProxyLink.parse("tg://proxy?server=h&secret=00"));          // no port
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=0&secret=00"));
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=65536&secret=00"));
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=44a&secret=00"));
        assertNotNull(ProxyLink.parse("tg://proxy?host=h&port=443&secret=00")); // Android's 'host' alias
    }

    @Test public void socksDropsSecretMtprotoDropsUser() {
        ProxyLink s = ProxyLink.parse("tg://socks?server=h&port=1080&user=u&pass=p&secret=zz");
        assertEquals("socks5|h|1080|u|p|", s.identity());
        ProxyLink m = ProxyLink.parse("tg://proxy?server=h&port=443&secret=ab&user=u&pass=p");
        assertEquals("mtproto|h|443|||ab", m.identity());
    }

    @Test public void webProxyHasNoPortAndHexSecretIsLowerCased() {
        ProxyLink w = ProxyLink.parse("tg://webproxy?server=Example.COM&secret=AABBCCDDEEFF00112233445566778899");
        assertNotNull(w);
        assertEquals(0, w.port);
        assertEquals("web|example.com|0|||aabbccddeeff00112233445566778899", w.identity());
        assertEquals("ddaabbccddeeff00112233445566778899",
                ProxyLink.parse("tg://webproxy?server=example.com&secret=DDAABBCCDDEEFF00112233445566778899").secret);
        assertNull(ProxyLink.parse("tg://webproxy?server=example.com&secret=abc"));          // not 32 hex digits
        assertNull(ProxyLink.parse("tg://webproxy?server=example.com:8443&secret=AABBCCDDEEFF00112233445566778899"));
    }

    /** Marked secret for hex aabbccddeeff00112233445566778899, built the way ProxySettings.encodeMarkedWebProxySecret does. */
    private static String marked(String hex) {
        byte[] b = new byte[hex.length() / 2 + 1];
        b[0] = 0x70;
        for (int i = 1; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(i * 2 - 2, i * 2), 16);
        return Base64Lite.encodeUrlNoPadding(b);
    }

    @Test public void webProxyWithPathKeepsPathCaseAndDecodesMarkedSecret() {
        String m = marked("aabbccddeeff00112233445566778899");
        assertEquals("cKq7zN3u_wARIjNEVWZ3iJk", m);                 // computed independently: see REVIEW R93
        ProxyLink w = ProxyLink.parse("tg://webproxy?server=Example.COM/Ws/Path&secret=" + m);
        assertNotNull(w);
        assertEquals("web|example.com/Ws/Path|0|||aabbccddeeff00112233445566778899", w.identity());
        // Lower-casing the marked secret (the old behaviour) corrupts it: Telegram rejects it, and so do we.
        assertNull(ProxyLink.parse("tg://webproxy?server=example.com/ws&secret=" + m.toLowerCase(java.util.Locale.ROOT)));
        // A plain hex secret is not valid with a path (ProxySettings.fromUri returns null for it).
        assertNull(ProxyLink.parse("tg://webproxy?server=example.com/ws&secret=aabbccddeeff00112233445566778899"));
        assertNull(ProxyLink.parse("tg://webproxy?server=example.com/-ws&secret=" + m));     // path must start alnum
        assertNull(ProxyLink.parse("tg://webproxy?server=example.com/w%20s&secret=" + m));
    }

    @Test public void settingsLinkRoundTripsTheIdentity() {
        String[] links = {
            "tg://proxy?server=h.example&port=443&secret=ee00112233445566778899aabbccddeeff6578616d706c652e636f6d&name=X",
            "https://t.me/socks?server=s.example&port=1080&user=a%20b%26c&pass=p%2Bq%C3%A9",
            "tg://webproxy?server=Example.COM&secret=AABBCCDDEEFF00112233445566778899",
            "tg://webproxy?server=example.com/Ws/Path&secret=" + marked("aabbccddeeff00112233445566778899"),
            "tg://proxy?server=%D0%BF%D1%80%D0%B8%D0%BC%D0%B5%D1%80.%D1%80%D1%84&port=443&secret=00",
        };
        for (String link : links) {
            ProxyLink a = ProxyLink.parse(link);
            assertNotNull(link, a);
            String canonical = a.settingsLink();
            ProxyLink b = ProxyLink.parse(canonical);
            assertNotNull(canonical, b);
            assertEquals(link, a.identity(), b.identity());
            assertNull(b.name);                                   // metadata is not part of it
        }
        assertEquals("tg://socks?server=s.example&port=1080&user=a%20b%26c&pass=p%2Bq%C3%A9",
                ProxyLink.parse(links[1]).settingsLink());
        assertEquals("tg://webproxy?server=example.com%2FWs%2FPath&secret=cKq7zN3u_wARIjNEVWZ3iJk",
                ProxyLink.parse(links[3]).settingsLink());
    }

    @Test public void listParameterMustBeHttps() {
        assertEquals("https://raw.githubusercontent.com/o/r/main/l.txt",
                ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&list=https%3A%2F%2Fraw.githubusercontent.com%2Fo%2Fr%2Fmain%2Fl.txt").list);
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&list=http%3A%2F%2Fexample.com%2Fl").list);
        // A t.me reference names a channel source (E1): this version does not keep it as the proxy's list.
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&list=https%3A%2F%2Ft.me%2FRaydikalx").list);
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&list=https%3A%2F%2Fu%3Ap%40example.com%2Fl").list);
    }

    @Test public void findAllInPastedText() {
        String s = "Fast ones: tg://proxy?server=a.example&port=443&secret=dd00000000000000000000000000000000, and\n"
                + "[two](https://t.me/proxy?server=b.example&port=8443&secret=ee000000000000000000000000000000000062.example).\n"
                + "t.me/socks?server=c.example&port=1080&user=u&pass=p! again tg://proxy?server=a.example&port=443&secret=dd00000000000000000000000000000000\n"
                + "not a host: xt.me/proxy?server=d.example&port=1&secret=00 broken: tg://proxy?server=e.example&secret=00";
        java.util.List<ProxyLink> links = ProxyLink.findAll(s, 10);
        assertEquals(3, links.size());                                    // the repeat counts once; xt.me and the broken one do not
        assertEquals("a.example", links.get(0).server);                   // the comma after the link is not part of it
        assertEquals("b.example", links.get(1).server);                   // the closing bracket ends it
        assertEquals(ProxyLink.Type.SOCKS5, links.get(2).type);           // without "https://", the "!" dropped
        assertEquals("p", links.get(2).pass);
        assertEquals(1, ProxyLink.findAll(s, 1).size());                  // at most max
        assertEquals(0, ProxyLink.findAll(null, 10).size());
    }

    @Test public void aListsLinkThatCarriesAProxyGivesThatProxyWithoutTheListsName() {
        // SPEC §3: the link starts with list, so name (and channel) are the list's, never the proxy's.
        String link = "https://t.me/proxy?list=https%3A%2F%2Fa.example%2Fl.txt&name=My%20list&channel=Someone"
                + "&server=1.2.3.4&port=443&secret=dd00000000000000000000000000000000";
        ProxyLink p = ProxyLink.parse(link);
        assertEquals("1.2.3.4", p.server);
        assertNull(p.name);
        assertNull(p.channel);
        assertEquals("https://a.example/l.txt", p.list);
        java.util.List<ProxyLink> pasted = ProxyLink.findAll("Our list: " + link, 5);
        assertEquals(1, pasted.size());
        assertNull(pasted.get(0).name);
        // With the server first it is a proxy's link: the name is the proxy's.
        assertEquals("NL", ProxyLink.parse("tg://proxy?server=1.2.3.4&port=443&secret=00&list=https%3A%2F%2Fa.example%2Fl.txt&name=NL").name);
    }

    @Test public void aNameEncodedForTheLinkSurvivesPasting() {
        // REVIEW R178: Android's Uri.encode keeps ' ( ) ! * as they are; a pasted link then ends at the quote or bracket,
        // and Telegram's link detection drops a trailing ! ' ( or an unbalanced ). QueryParams.encode keeps none of them.
        String name = "Ali's (fast)! *1*";
        String enc = QueryParams.encode(name);
        for (char c : "'()!*".toCharArray()) assertEquals(-1, enc.indexOf(c));
        String link = "https://t.me/proxy?server=1.2.3.4&port=443&secret=dd00000000000000000000000000000000&name=" + enc;
        java.util.List<ProxyLink> pasted = ProxyLink.findAll("(" + link + ")", 5);
        assertEquals(1, pasted.size());
        assertEquals(name, pasted.get(0).name);
    }

    @Test public void aProxyLinkWithAProxysFieldsIsNeverAUsername() {
        // REVIEW R180: valid or not, these are proxy links; a client says when one is invalid.
        assertTrue(ProxyLink.hasProxyFields("https://t.me/proxy?server=1.2.3.4"));           // no port
        assertTrue(ProxyLink.hasProxyFields("https://t.me/proxy?server=&port=443&secret=00"));
        assertTrue(ProxyLink.hasProxyFields("tg://socks?host=s.example"));
        assertTrue(ProxyLink.hasProxyFields("https://t.me/webproxy?server=bad%20host&secret=00"));
        assertTrue(ProxyLink.hasProxyFields("tg:proxy?secret=00"));
        assertTrue(ProxyLink.hasProxyFields("https://t.me/socks?list=https%3A%2F%2Fa.example%2Fl.txt"));
        // A username's own links are not: a message to @proxy, its profile, no query, another path or host.
        assertFalse(ProxyLink.hasProxyFields("https://t.me/proxy?text=hi"));
        assertFalse(ProxyLink.hasProxyFields("https://t.me/proxy?profile"));
        assertFalse(ProxyLink.hasProxyFields("https://t.me/proxy"));
        assertFalse(ProxyLink.hasProxyFields("https://t.me/proxy?"));
        assertFalse(ProxyLink.hasProxyFields("https://t.me/proxyx?server=1.2.3.4"));
        assertFalse(ProxyLink.hasProxyFields("https://example.com/proxy?server=1.2.3.4"));
        assertFalse(ProxyLink.hasProxyFields("https://t.me/proxy?SERVER=1.2.3.4"));
        assertFalse(ProxyLink.hasProxyFields(null));
    }

    @Test public void badChannelIsDropped() {
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&channel=bad%20name").channel);
        assertEquals("good_1", ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&channel=%40good_1").channel);
    }

    @Test public void fakeTlsIsDecidedAsTgnetDoes() {
        final String key = "0123456789abcdef0123456789abcdef";
        assertTrue(ProxyLink.isFakeTls("ee" + key + "676f6f676c652e636f6d"));       // google.com
        assertTrue(ProxyLink.isFakeTls("EE" + key.toUpperCase(java.util.Locale.ROOT) + "676F6F676C652E636F6D"));
        assertTrue("one byte of domain is enough", ProxyLink.isFakeTls("ee" + key + "61"));
        assertTrue("an odd digit at the end is dropped", ProxyLink.isFakeTls("ee" + key + "616"));
        assertFalse("no domain: the key alone", ProxyLink.isFakeTls("ee" + key));
        assertFalse(ProxyLink.isFakeTls("ee" + key + "6"));
        assertFalse(ProxyLink.isFakeTls("dd" + key + "676f6f676c652e636f6d"));
        assertFalse(ProxyLink.isFakeTls(key.substring(2) + "ee"));
        // The same in Base64, as many links carry it.
        assertTrue(ProxyLink.isFakeTls("7gEjRWeJq83vASNFZ4mrze9nb29nbGUuY29t"));
        assertTrue(ProxyLink.isFakeTls("7gEjRWeJq83vASNFZ4mrze9h"));
        assertFalse("no domain", ProxyLink.isFakeTls("7gEjRWeJq83vASNFZ4mrze8"));
        assertFalse("0xEF", ProxyLink.isFakeTls("7wEjRWeJq83vASNFZ4mrze9nb29nbGUuY29t"));
        assertFalse("0xDD", ProxyLink.isFakeTls("3QEjRWeJq83vASNFZ4mrze8"));
        assertFalse(ProxyLink.isFakeTls("not a secret, not Base64 either"));
        assertFalse("Persian digits are no hex", ProxyLink.isFakeTls("ee" + key + "\u06f6\u06f1"));
        assertFalse(ProxyLink.isFakeTls(""));
        assertFalse(ProxyLink.isFakeTls(null));
    }
}
