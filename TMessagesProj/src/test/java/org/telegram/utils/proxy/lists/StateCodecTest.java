package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;

public class StateCodecTest {

    private static ListsState sample() {
        ListsState s = new ListsState();
        ListsState.ListInfo my = new ListsState.ListInfo();
        my.id = "my";
        s.lists.add(my);
        ListsState.ListInfo l = new ListsState.ListInfo();
        l.id = "u1";
        l.title = "لیست من 🇩🇪";     // Persian + flag
        l.sourceType = "url";
        l.sourceValue = "https://raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/top100.txt";
        l.gate = "OPEN";
        l.updateIntervalHours = 1;
        l.metaUpdateIntervalHours = 3;
        l.retryNotBefore = 1796515260000L;
        l.updateIntervalMinutes = 30;
        l.autoUpdate = false;
        l.preferSponsored = false;
        l.etag = "\"abc\"";
        l.lastUpdatedAt = 1796515200000L;
        l.lastError = null;
        l.providerChannel = "Raydikalx";
        l.expireAtSec = -5;                                  // negative numbers survive too
        l.curatorVerified = true;
        l.verifiedAt = 1796515100000L;
        l.curatorChannel = "Raydikalx";
        l.curatorUrl = l.sourceValue;
        l.curatorVerifiedBy = "about";
        l.curatorCheckedAt = 1796515150000L;
        l.curatorCheckFailed = true;
        l.curatorPostedBy = "raydikalx";
        l.mirrors.add("https://cdn.jsdelivr.net/gh/0xRadikal/Free-Telegram-Proxy@main/top100.txt");
        s.lists.add(l);
        ListsState.Membership m = new ListsState.Membership();
        m.proxyId = "mtproto|h|443|||00";
        m.listId = "u1";
        m.providerName = "NL · Classic #1";
        m.position = 7;
        m.placementRank = 1;
        m.placementFromSec = 100;
        m.placementUntilSec = 200;
        s.memberships.add(m);
        ListsState.ProxyMeta p = new ListsState.ProxyMeta();
        p.proxyId = "mtproto|h|443|||00";
        p.customName = "Fast one";
        p.pinned = true;
        p.failStreak = 2;
        p.lastGoodLatencyMs = 84;
        s.proxies.put(p.proxyId, p);
        return s;
    }

    @Test public void roundTrip() {
        ListsState d = StateCodec.decode(StateCodec.encode(sample()));
        assertNotNull(d);
        assertEquals(2, d.lists.size());
        ListsState.ListInfo l = d.list("u1");
        assertEquals("لیست من 🇩🇪", l.title);
        assertEquals("url", l.sourceType);
        assertEquals(1, l.updateIntervalHours);
        assertEquals(3, l.metaUpdateIntervalHours);
        assertEquals(1796515260000L, l.retryNotBefore);
        assertEquals(30, l.updateIntervalMinutes);
        assertFalse(l.autoUpdate);
        assertTrue(d.lists.get(0).autoUpdate);                    // the default: on
        assertTrue(l.autoSwitch);
        assertFalse(l.preferSponsored);
        assertEquals("\"abc\"", l.etag);
        assertEquals(1796515200000L, l.lastUpdatedAt);
        assertNull(l.lastError);
        assertEquals(-5, l.expireAtSec);
        assertTrue(l.curatorVerified);
        assertEquals(1796515100000L, l.verifiedAt);
        assertEquals("Raydikalx", l.curatorChannel);                // M5: the curator check (tags 32 to 37)
        assertEquals(l.sourceValue, l.curatorUrl);
        assertEquals("about", l.curatorVerifiedBy);
        assertEquals(1796515150000L, l.curatorCheckedAt);
        assertTrue(l.curatorCheckFailed);
        assertEquals("raydikalx", l.curatorPostedBy);
        ListsState.ListInfo my = d.lists.get(0);                    // a list never checked: all at their defaults
        assertNull(my.curatorChannel);
        assertNull(my.curatorPostedBy);
        assertEquals(0, my.curatorCheckedAt);
        assertFalse(my.curatorCheckFailed);
        assertEquals(1, l.mirrors.size());
        assertEquals("my", d.lists.get(0).id);
        assertEquals("OPEN", d.lists.get(0).gate);                // default kept
        ListsState.Membership m = d.memberships.get(0);
        assertEquals(7, m.position);
        assertEquals(1, m.placementRank);
        assertEquals(200, m.placementUntilSec);
        ListsState.ProxyMeta p = d.proxies.get("mtproto|h|443|||00");
        assertEquals("Fast one", p.customName);
        assertTrue(p.pinned);
        assertEquals(84, p.lastGoodLatencyMs);
        assertEquals(0, p.lastOkAt);
    }

    @Test public void deletedProxiesOfAListRoundTrip() {
        // Round 12: the proxies the user deleted from a list are kept with it (tag 31), in order; a state written
        // before round 12 reads as "none deleted".
        ListsState s = sample();
        s.list("u1").deleted.add("mtproto|gone.example|443|||ee00");
        s.list("u1").deleted.add("socks5|1.2.3.4|1080|u|p|");
        ListsState d = StateCodec.decode(StateCodec.encode(s));
        assertNotNull(d);
        assertEquals(Arrays.asList("mtproto|gone.example|443|||ee00", "socks5|1.2.3.4|1080|u|p|"),
                new java.util.ArrayList<>(d.list("u1").deleted));
        assertTrue(d.list("my").deleted.isEmpty());
        assertTrue(StateCodec.decode(StateCodec.encode(sample())).list("u1").deleted.isEmpty());
    }

    @Test public void unknownFieldsAreSkipped() {
        byte[] b = StateCodec.encode(sample());
        // Insert an unknown tag (99) with a 3-byte value right after the first list record's first field: tag 1, length 2, "my".
        int at = indexOf(b, new byte[] {1, 2, 'm', 'y'}) + 4;
        assertTrue(at >= 4);
        byte[] withUnknown = new byte[b.length + 5];
        System.arraycopy(b, 0, withUnknown, 0, at);
        withUnknown[at] = 99; withUnknown[at + 1] = 3; withUnknown[at + 2] = 'x'; withUnknown[at + 3] = 'y'; withUnknown[at + 4] = 'z';
        System.arraycopy(b, at, withUnknown, at + 5, b.length - at);
        ListsState d = StateCodec.decode(withUnknown);
        assertNotNull(d);
        assertEquals("my", d.lists.get(0).id);
        assertEquals("u1", d.lists.get(1).id);
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    @Test public void sharedIdentityIsStoredOnce() {
        ListsState s = sample();
        ListsState.Membership second = new ListsState.Membership();
        second.proxyId = "mtproto|h|443|||00";                     // the same proxy in a second list
        second.listId = "my";
        s.memberships.add(second);
        byte[] b = StateCodec.encode(s);
        byte[] id = "mtproto|h|443|||00".getBytes(StandardCharsets.UTF_8);
        int first = indexOf(b, id);
        assertTrue(first > 0);
        assertEquals(-1, indexOf(Arrays.copyOfRange(b, first + id.length, b.length), id));
        ListsState d = StateCodec.decode(b);
        assertEquals(2, d.memberships.size());
        assertEquals("mtproto|h|443|||00", d.memberships.get(1).proxyId);
        assertEquals("my", d.memberships.get(1).listId);
    }

    @Test public void badIdentityIndexIsCorrupt() {
        ListsState s = new ListsState();
        ListsState.ProxyMeta p = new ListsState.ProxyMeta();
        p.proxyId = "x";
        s.proxies.put("x", p);
        byte[] b = StateCodec.encode(s);
        // Layout: P L 1 | 1 id: len 1 "x" | 0 lists | 0 memberships | 1 proxy: tag 1, len 1, ref 0 (zigzag 0) | ...
        int ref = indexOf(b, new byte[] {1, 1, 0});
        assertTrue(ref > 0);
        b[ref + 2] = 2;                                             // index 1: out of range
        assertNull(StateCodec.decode(b));
    }

    @Test public void corruptInputNeverThrows() {
        byte[] b = StateCodec.encode(sample());
        for (int cut = 0; cut < b.length; cut++) {
            assertNull("truncated at " + cut, StateCodec.decode(Arrays.copyOf(b, cut)));
        }
        byte[] wrongMagic = b.clone();
        wrongMagic[0] = 'X';
        assertNull(StateCodec.decode(wrongMagic));
        byte[] future = b.clone();
        future[2] = 2;                                             // unknown major version: keep defaults
        assertNull(StateCodec.decode(future));
        byte[] trailing = Arrays.copyOf(b, b.length + 1);
        assertNull(StateCodec.decode(trailing));
        assertNull(StateCodec.decode(new byte[] {'P', 'L', 1, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x0F}));
    }

    @Test public void fullSizeStateStaysSmallAndFast() {
        ListsState s = new ListsState();
        for (int i = 0; i < Limits.MAX_LISTS; i++) {
            ListsState.ListInfo l = new ListsState.ListInfo();
            l.id = "l" + i;
            l.sourceType = "url";
            l.sourceValue = "https://example.com/list/" + i + ".txt";
            s.lists.add(l);
        }
        for (int i = 0; i < Limits.MAX_TOTAL_PROXIES; i++) {
            String id = "mtproto|host" + i + ".example.com|443|||ee00112233445566778899aabbccddeeff6578616d706c652e636f6d";
            ListsState.Membership m = new ListsState.Membership();
            m.proxyId = id;
            m.listId = "l" + (i % Limits.MAX_LISTS);
            m.providerName = "🇳🇱 NL · FakeTLS #" + i;
            m.country = "NL";
            m.position = i;
            s.memberships.add(m);
            ListsState.ProxyMeta p = new ListsState.ProxyMeta();
            p.proxyId = id;
            p.lastGoodLatencyMs = 100 + i;
            p.lastCheckAt = 1796515200000L;
            s.proxies.put(id, p);
        }
        long t0 = System.nanoTime();
        byte[] b = StateCodec.encode(s);
        ListsState d = StateCodec.decode(b);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertNotNull(d);
        assertEquals(Limits.MAX_TOTAL_PROXIES, d.memberships.size());
        System.out.println("StateCodec full-size state: " + b.length + " bytes, " + ms + " ms");
        assertTrue("encoded size " + b.length, b.length < 400 * 1024);
        assertTrue("took " + ms + " ms", ms < 5000);          // generous: shared CI runners are slow
    }

    @Test public void zeroAndDefaultsRoundTripExactly() {
        ListsState s = new ListsState();
        ListsState.ProxyMeta zero = new ListsState.ProxyMeta();
        zero.proxyId = "a";
        zero.lastGoodLatencyMs = 0;                                // a real 0 ms must not come back as "unknown"
        s.proxies.put("a", zero);
        ListsState.ProxyMeta unknown = new ListsState.ProxyMeta();
        unknown.proxyId = "b";                                     // default -1 stays -1
        s.proxies.put("b", unknown);
        ListsState d = StateCodec.decode(StateCodec.encode(s));
        assertEquals(0, d.proxies.get("a").lastGoodLatencyMs);
        assertEquals(-1, d.proxies.get("b").lastGoodLatencyMs);
        assertEquals(Long.MIN_VALUE, roundTripLatency(Long.MIN_VALUE));
        assertEquals(Long.MAX_VALUE, roundTripLatency(Long.MAX_VALUE));
    }

    private static long roundTripLatency(long v) {
        ListsState s = new ListsState();
        ListsState.ProxyMeta p = new ListsState.ProxyMeta();
        p.proxyId = "x";
        p.lastGoodLatencyMs = v;
        s.proxies.put("x", p);
        return StateCodec.decode(StateCodec.encode(s)).proxies.get("x").lastGoodLatencyMs;
    }

    @Test public void emptyStateRoundTrips() {
        ListsState d = StateCodec.decode(StateCodec.encode(new ListsState()));
        assertNotNull(d);
        assertTrue(d.lists.isEmpty() && d.memberships.isEmpty() && d.proxies.isEmpty());
    }
}
