package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class ListDocumentParserTest {

    private static byte[] example(String name) throws Exception {
        return Examples.bytes(name);
    }

    private static ListDocument parse(String text) throws Exception {
        return ListDocumentParser.parse(text.getBytes(StandardCharsets.UTF_8), null);
    }

    private static String b64(String s) {
        return Base64Lite.encodeUrlNoPadding(s.getBytes(StandardCharsets.UTF_8)).replace('-', '+').replace('_', '/');
    }

    @Test public void curatedTextExample() throws Exception {
        ListDocument d = ListDocumentParser.parse(example("curated-fast.example.txt"), null);
        assertEquals(ListDocument.Format.TEXT, d.format);
        assertEquals(5, d.entries.size());
        assertEquals(0, d.skippedInvalid);
        assertEquals("Raydikalx Fast", d.meta.title);
        assertEquals(Integer.valueOf(1), d.meta.updateIntervalHours);
        assertEquals("Raydikalx", d.meta.channel);
        assertEquals("US", d.meta.testedFrom);
        assertEquals("https://t.me/ConfigExBot", d.meta.supportUrl);
        assertEquals("ConfigExBot", d.meta.reportBot);
        assertTrue(d.meta.announce.startsWith("Tested 3x"));
        assertEquals(1, d.meta.mirrors.size());
        assertEquals("🇳🇱 NL · Classic #1", d.entries.get(0).link.name);
        assertEquals(0, d.entries.get(0).position);
    }

    @Test public void curatedJsonExampleWithReportedQuality() throws Exception {
        ListDocument d = ListDocumentParser.parse(example("curated-fast.example.json"), null);
        assertEquals(ListDocument.Format.JSON, d.format);
        assertEquals(5, d.entries.size());
        ListDocument.Entry e = d.entries.get(0);
        assertEquals(ProxyLink.Type.MTPROTO, e.link.type);         // "type":"classic" means MTProto
        assertEquals("NL", e.country);
        assertEquals(0.8987, e.uptime, 1e-9);
        assertEquals(Integer.valueOf(79), e.checks);
        assertEquals(Integer.valueOf(95), e.rttMs);
        assertEquals("ConfigExBot", d.meta.reportBot);
    }

    @Test public void sponsoredExamples() throws Exception {
        ListDocument t = ListDocumentParser.parse(example("sponsored.example.txt"), null);
        assertEquals(6, t.entries.size());                          // featured link is also listed once: deduplicated
        ListDocument.Entry sp = null;
        for (ListDocument.Entry e : t.entries) if (e.placement != null) sp = e;
        assertNotNull(sp);
        assertEquals("203.0.113.10", sp.link.server);
        assertEquals(1, sp.placement.rank);
        assertEquals(1796515200L, sp.placement.from);
        assertEquals(1797120000L, sp.placement.until);
        assertEquals(Long.valueOf(1240), t.meta.audienceUsers);
        assertEquals("ConfigExBot", t.meta.promoteBot);
        ListDocument j = ListDocumentParser.parse(example("sponsored.example.json"), null);
        assertEquals("ExampleOperator", j.entries.get(0).placement.sponsor);
        assertEquals(Long.valueOf(830), j.meta.audienceActive7d);
    }

    @Test public void base64BodyIsDetected() throws Exception {
        ListDocument d = parse(b64("tg://proxy?server=h1.example&port=443&secret=00\n"));
        assertEquals(ListDocument.Format.BASE64, d.format);
        assertEquals(1, d.entries.size());
    }

    @Test public void hexOnlyBodyFallsBackToTextAndIsUnusable() throws Exception {
        ListDocument d = parse("838619267a919dacbdef5e65f34a1043");
        assertEquals(ListDocument.Format.TEXT, d.format);
        assertFalse(d.isUsable());
        assertEquals(1, d.skippedInvalid);
    }

    @Test public void mixedV2RaySubscriptionKeepsOnlyTelegramProxies() throws Exception {
        ListDocument d = parse("vless://uuid@h:443?security=reality#x\nss://YWVz@h:8388#y\n"
                + "tg://proxy?server=h2.example&port=443&secret=00\nhttps://example.com/page\ntg://resolve?domain=x\ngarbage");
        assertEquals(1, d.entries.size());
        assertEquals(1, d.skippedInvalid);                          // only "garbage"; other apps' links are silent
    }

    @Test public void brokenProxyLinkIsCounted() throws Exception {
        assertEquals(1, parse("tg://proxy?server=h").skippedInvalid);
    }

    @Test public void captivePortalHtmlIsNotAList() throws Exception {
        assertFalse(parse("<html><body>Please log in</body></html>").isUsable());
    }

    @Test public void headersWinOverBody() throws Exception {
        Map<String, List<String>> headers = new HashMap<>();
        headers.put("Profile-Title", Collections.singletonList("base64:" + b64("Header Title")));
        headers.put("subscription-userinfo", Collections.singletonList("upload=0; download=1; total=0; expire=1790951622"));
        ListDocument d = ListDocumentParser.parse(("#profile-title: Body Title\ntg://proxy?server=h3.example&port=1&secret=00")
                .getBytes(StandardCharsets.UTF_8), headers);
        assertEquals("Header Title", d.meta.title);
        assertEquals(Long.valueOf(1790951622L), d.meta.expireAt);
    }

    @Test public void capDedupeAndTruncation() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 250; i++) sb.append("tg://proxy?server=h").append(i).append(".example&port=443&secret=00\n");
        sb.append("tg://proxy?server=h0.example&port=443&secret=00&name=dup\n");
        ListDocument d = parse(sb.toString());
        assertEquals(Limits.MAX_ENTRIES_PER_LIST, d.entries.size());
        assertTrue(d.truncated);
        // First occurrence wins: h0 keeps its first position and its first (nameless) version.
        assertEquals("h0.example", d.entries.get(0).link.server);
        assertNull(d.entries.get(0).link.name);
        assertEquals("h199.example", d.entries.get(Limits.MAX_ENTRIES_PER_LIST - 1).link.server);
        for (ListDocument.Entry e : d.entries) assertNull(e.link.name);
    }

    @Test public void unsafeEntriesAreFiltered() throws Exception {
        ListDocument d = parse("tg://proxy?server=127.0.0.1&port=1&secret=00\ntg://proxy?server=10.0.0.1&port=1&secret=00\n"
                + "tg://proxy?server=127.1&port=1&secret=00\ntg://proxy?server=8.8.8.8&port=1&secret=00");
        assertEquals(3, d.filteredUnsafe);
        assertEquals(1, d.entries.size());
    }

    @Test public void bomCrlfAndLongLines() throws Exception {
        char[] longLine = new char[Limits.MAX_LINE_CHARS + 10];
        Arrays.fill(longLine, 'a');
        ListDocument d = parse("﻿#profile-title: T\r\ntg://proxy?server=h4.example&port=1&secret=00\r\n" + new String(longLine) + "\r\n");
        assertEquals("T", d.meta.title);
        assertEquals(1, d.entries.size());
        assertEquals(1, d.skippedInvalid);
    }

    @Test public void tooLargeBodyThrows() {
        try {
            ListDocumentParser.parse(new byte[Limits.MAX_BODY_BYTES + 1], null);
            fail();
        } catch (ListDocumentParser.TooLargeException expected) {
            // ok
        }
    }

    @Test public void invalidJsonIsUnusable() throws Exception {
        ListDocument d = parse("{not json");
        assertTrue(d.invalidJson);
        assertFalse(d.isUsable());
    }

    @Test public void existingFeedShapeIsAcceptedAsIs() throws Exception {
        ListDocument d = parse("[{\"server\":\"77.238.241.225\",\"port\":8880,\"secret\":\"79e344818749bd7ac519130220c25d09\",\"type\":\"classic\","
                + "\"ip\":\"77.238.241.225\",\"country\":\"NL\",\"asn\":216071,\"asn_org\":\"X\",\"rtt_ms\":131,\"uptime\":0.9896,\"checks\":96,"
                + "\"sources\":[\"a\"]},{\"server\":\"s.example\",\"port\":\"1080\",\"type\":\"socks5\",\"user\":\"u\",\"pass\":\"p\"},42]");
        assertEquals(2, d.entries.size());
        assertEquals(1, d.skippedInvalid);                          // the bare number
        assertEquals(ProxyLink.Type.SOCKS5, d.entries.get(1).link.type);
        assertEquals(1080, d.entries.get(1).link.port);
    }

    @Test public void jsonFieldsOverrideParametersInsideLink() throws Exception {
        ListDocument d = parse("{\"proxies\":[{\"link\":\"tg://proxy?server=h5.example&port=1&secret=00&name=A\",\"name\":\"B\"}]}");
        assertEquals("B", d.entries.get(0).link.name);
    }

    @Test public void jsonOverrideKeepsPathWebProxyIntact() throws Exception {
        // 0x70 + aabbccddeeff00112233445566778899, Base64url: the link form ProxySettings expects with a path.
        String link = "tg://webproxy?server=example.com/ws&secret=cKq7zN3u_wARIjNEVWZ3iJk&name=A";
        ListDocument d = parse("{\"proxies\":[{\"link\":\"" + link + "\",\"name\":\"B\",\"channel\":\"@Raydikalx\"}]}");
        assertEquals(1, d.entries.size());
        ProxyLink l = d.entries.get(0).link;
        assertEquals("B", l.name);
        assertEquals("Raydikalx", l.channel);
        assertEquals("web|example.com/ws|0|||aabbccddeeff00112233445566778899", l.identity());
        // An override that sanitizes to nothing removes the link's own value (explicit JSON fields win).
        ListDocument blank = parse("{\"proxies\":[{\"link\":\"" + link + "\",\"name\":\"\\u202e \"}]}");
        assertNull(blank.entries.get(0).link.name);
    }

    @Test public void featuredLinesImpliedEntriesDuplicateAndOutOfRangeRanks() throws Exception {
        String a = "tg://proxy?server=a.example&port=1&secret=00", b = "tg://proxy?server=b.example&port=1&secret=00";
        ListDocument d = parse("#profile-featured: 1 | 100 | 200 | " + a + "\n#profile-featured: 1 | 100 | 200 | " + b
                + "\n#profile-featured: 4 | 100 | 200 | " + b + "\n#profile-featured: 2 | 300 | 200 | " + b + "\n");
        assertEquals(1, d.entries.size());                          // only the valid placement added its entry
        assertEquals("a.example", d.entries.get(0).link.server);
        assertEquals(1, d.entries.get(0).placement.rank);
    }

    @Test public void personalFlagAndVersion() throws Exception {
        ListDocument d = parse("#profile-personal: 1\n#profile-version: 1\ntg://proxy?server=h6.example&port=1&secret=00");
        assertTrue(d.meta.personal);
        assertEquals(Integer.valueOf(1), d.meta.version);
    }

    @Test public void updateIntervalIsClamped() throws Exception {
        assertEquals(Integer.valueOf(168), parse("#profile-update-interval: 9999\ntg://proxy?server=h7.example&port=1&secret=00").meta.updateIntervalHours);
        assertEquals(Integer.valueOf(1), parse("#profile-update-interval: 0\ntg://proxy?server=h7.example&port=1&secret=00").meta.updateIntervalHours);
    }
}
