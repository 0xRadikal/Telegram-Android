package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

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
        // R29: "proxylist" must never be read as an MTProto proxy link.
        assertNull(ProxyLink.parse("tg://proxylist?url=https%3A%2F%2Fexample.com%2Fl.txt"));
        assertNull(ProxyLink.parse("https://t.me/proxylist?server=h&port=1&secret=00"));
        assertNull(ProxyLink.parse("https://t.me/proxyfoo?server=h&port=1&secret=00"));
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

    @Test public void webProxyHasNoPortAndIsLowerCased() {
        ProxyLink w = ProxyLink.parse("tg://webproxy?server=Example.COM/path&secret=AABBCCDDEEFF00112233445566778899");
        assertNotNull(w);
        assertEquals(0, w.port);
        assertEquals("web|example.com/path|0|||aabbccddeeff00112233445566778899", w.identity());
    }

    @Test public void listParameterMustBeHttps() {
        assertEquals("https://raw.githubusercontent.com/o/r/main/l.txt",
                ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&list=https%3A%2F%2Fraw.githubusercontent.com%2Fo%2Fr%2Fmain%2Fl.txt").list);
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&list=http%3A%2F%2Fexample.com%2Fl").list);
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&list=https%3A%2F%2Fu%3Ap%40example.com%2Fl").list);
    }

    @Test public void badChannelIsDropped() {
        assertNull(ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&channel=bad%20name").channel);
        assertEquals("good_1", ProxyLink.parse("tg://proxy?server=h&port=1&secret=00&channel=%40good_1").channel);
    }
}
