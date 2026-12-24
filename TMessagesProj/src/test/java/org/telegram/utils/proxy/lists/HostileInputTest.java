package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.Test;

/**
 * What others have written reaches the app as list documents, links and names, and its own state after a crash: thousands of
 * them, damaged at random, always the same ones (REVIEW R220). Nothing may throw, exceed a limit, or show a name that is none.
 */
public class HostileInputTest {

    private static final String[] PIECES = {"a", "Z", "0", "9", "-", "_", ".", "/", "?", "&", "=", "#", "%", "+", " ", "\t", "\n", "\r",
            "\"", "<", "\\", "{", "}", "[", "]", ":", ",", "@", "~", "*", "(", "\u0000", "\u00a0", "\u200b", "\u200c", "\u200d", "\u200e",
            "\u202e", "\u2066", "\ufeff", "\u2028", "\u061c", "\u3164", "\u06cc", "\u06a9", "\u00e9", "\u0130", "\u6f22", "\ud83c\uddee\ud83c\uddf7",
            "\ud83d\udc4d\ud83c\udffd", "\u2764\ufe0f", "\u0301", "\ud83d", "\udc00", "\\ud83d", "\\u3164", "\\u2028", "%41", "%zz", "%F0%9F",
            "list=", "server=", "&name=", "&port=443", "&secret=dd", "tg://proxy?", "https://t.me/proxy?", "t.me/"};

    private final Random r = new Random(220);

    private String text(int most) {
        final StringBuilder b = new StringBuilder();
        for (int i = r.nextInt(most + 1); i > 0; i--) b.append(PIECES[r.nextInt(PIECES.length)]);
        return b.toString();
    }

    private static byte[] insert(byte[] a, int at, byte[] x) {
        final byte[] c = new byte[a.length + x.length];
        System.arraycopy(a, 0, c, 0, at);
        System.arraycopy(x, 0, c, at, x.length);
        System.arraycopy(a, at, c, at + x.length, a.length - at);
        return c;
    }

    /** Cut off, garbled, a part twice or lost, something foreign in the middle, other line ends, Base64 around it. */
    private byte[] damage(byte[] in) {
        byte[] b = in.clone();
        for (int k = 1 + r.nextInt(3); k > 0; k--) {
            final int at = b.length == 0 ? 0 : r.nextInt(b.length), n = Math.min(b.length - at, r.nextInt(300));
            switch (r.nextInt(8)) {
                case 0: b = Arrays.copyOf(b, at); break;
                case 1: for (int i = r.nextInt(8); i > 0 && b.length > 0; i--) b[r.nextInt(b.length)] = (byte) r.nextInt(256); break;
                case 2: b = insert(b, at, Arrays.copyOfRange(b, at, at + n)); break;
                case 3: b = insert(Arrays.copyOf(b, at), at, Arrays.copyOfRange(b, at + n, b.length)); break;
                case 4: b = insert(b, at, text(20).getBytes(StandardCharsets.UTF_8)); break;
                case 5: b = new String(b, StandardCharsets.ISO_8859_1).replace("\n", "\r\n").getBytes(StandardCharsets.ISO_8859_1); break;
                case 6: b = insert(b, at, "\"port\":1e999,\"update_interval\":-99999999999999999999,".getBytes(StandardCharsets.UTF_8)); break;
                default: b = Base64.getMimeEncoder().encode(b); break;
            }
        }
        return b;
    }

    private static void checkName(String name, int most) {
        if (name == null) return;
        assertTrue("too long: " + name, name.codePointCount(0, name.length()) <= most);
        assertEquals("clean already", name, NameSanitizer.sanitize(name, most)); // null for a name that shows nothing
        for (int i = 0; i < name.length(); i += Character.charCount(name.codePointAt(i))) {
            assertTrue("U+" + Integer.toHexString(name.codePointAt(i)), !NameSanitizer.isRemoved(name.codePointAt(i)));
        }
    }

    @Test public void damagedDocuments() throws Exception {
        final List<byte[]> documents = new ArrayList<>();
        for (String f : new String[] {"curated-fast.example.txt", "curated-fast.example.json", "sponsored.example.txt", "sponsored.example.json"}) {
            documents.add(Examples.bytes(f));
        }
        documents.add("<html><head><title>Login</title></head><body><a href=\"https://t.me/proxy?server=1.2.3.4&port=443&secret=dd\">x</a></body></html>".getBytes(StandardCharsets.UTF_8));
        documents.add(new byte[0]);
        int usable = 0;
        for (int i = 0; i < 6_000; i++) {
            final ListDocument d = ListDocumentParser.parse(damage(documents.get(i % documents.size())), null);
            if (d.isUsable()) usable++;
            assertTrue(d.entries.size() <= Limits.MAX_ENTRIES_PER_LIST);
            final Set<String> seen = new HashSet<>();
            for (int k = 0; k < d.entries.size(); k++) {
                final ListDocument.Entry e = d.entries.get(k);
                assertTrue("the same proxy twice", seen.add(e.identity()));
                assertEquals("its place", k, e.position);
                assertTrue(!e.link.server.isEmpty() && (e.link.type == ProxyLink.Type.WEB || e.link.port > 0 && e.link.port <= 65_535));
                checkName(e.link.name, Limits.MAX_NAME_CODE_POINTS);
            }
            checkName(d.meta.title, Limits.MAX_NAME_CODE_POINTS);
            checkName(d.meta.announce, Limits.MAX_ANNOUNCE_CODE_POINTS);
            assertTrue(d.meta.mirrors.size() <= Limits.MAX_MIRRORS);
            final Integer hours = d.meta.updateIntervalHours;
            assertTrue(hours == null || hours >= Limits.MIN_UPDATE_HOURS && hours <= Limits.MAX_UPDATE_HOURS);
        }
        assertTrue("most are still lists, or this would test little (" + usable + ")", usable > 1_500);
    }

    @Test public void linksAndNames() {
        final ProxyLink proxy = ProxyLink.parse("tg://proxy?server=1.2.3.4&port=443&secret=dd0123456789abcdef0123456789abcdef");
        for (int i = 0; i < 20_000; i++) {
            final String name = text(30);
            checkName(NameSanitizer.sanitize(name, 64), 64);
            final ProxyListLink shared = ProxyListLink.ofUrl("https://example.com/list.txt?" + i, name);
            assertNotNull(shared);
            final ProxyListLink read = ProxyListLink.parse((r.nextBoolean() ? shared.withProxy(proxy) : shared).link());
            assertNotNull(name, read);
            assertEquals(shared.value, read.value);
            assertEquals("a name survives being shared", shared.name, read.name);
            final String any = (r.nextBoolean() ? "" : "https://t.me/proxy?") + text(25);
            ProxyLink.parse(any);
            ProxyLink.hasProxyFields(any);
            ProxyLink.findAll(any, 50);
            ProxyListLink.parse(any);
            ProxyListLink.fromText(any);
            ProxyListLink.normalizeUrl(any);
            ProxyListCard.cardLink(Arrays.asList(any, name));
            ProxyListCard.host(any);
            Base64Lite.decode(any);
        }
    }

    @Test public void damagedStates() {
        final ListsState s = new ListsState();
        for (int i = 0; i < 3; i++) {
            final ListsState.ListInfo l = new ListsState.ListInfo();
            l.id = "L" + i;
            l.title = "List " + i;
            l.sourceValue = "https://example.com/" + i;
            l.deleted.add("mtproto|" + i);
            s.lists.add(l);
            for (int k = 0; k < 5; k++) {
                final ListsState.Membership m = new ListsState.Membership();
                m.listId = l.id;
                m.proxyId = "p" + k;
                m.position = k;
                s.memberships.add(m);
            }
        }
        final byte[] good = StateCodec.encode(s);
        for (int i = 0; i < 20_000; i++) {
            byte[] b = good.clone();
            for (int k = 1 + r.nextInt(4); k > 0; k--) b[r.nextInt(b.length)] = (byte) r.nextInt(256);
            if (r.nextInt(4) == 0) b = Arrays.copyOf(b, r.nextInt(b.length));
            final ListsState read = StateCodec.decode(b); // null: the app keeps the bytes and starts empty
            if (read != null) {
                final byte[] again = StateCodec.encode(read);
                assertArrayEquals("saved again, it stays the same", again, StateCodec.encode(StateCodec.decode(again)));
            }
        }
    }
}
