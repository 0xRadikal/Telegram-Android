package org.telegram.utils.proxy.lists;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Versioned, forward-compatible binary format for {@link ListsState} (stored as Base64 under "proxy_lists_v1").
 * Layout: magic 'P','L', format version, a table of proxy identities, then three sections (lists, memberships,
 * proxies). Memberships and proxies refer to an identity by its index in the table, so a long FakeTLS secret is
 * stored once, not once per list.
 * Every record is a sequence of TLV fields: tag (1 byte), length (varint), value; tag 0 ends the record.
 * Numbers are zigzag varints. A reader skips tags it does not know, so a newer writer can add fields without
 * breaking an older reader. decode() never throws: corrupt or unsupported input returns null and the caller keeps
 * its defaults — Telegram's own "proxy_list" is a separate key and is never touched by this codec.
 */
public final class StateCodec {
    private StateCodec() {}

    public static final int VERSION = 1;
    private static final int MAX_RECORDS = 20_000;

    // ---------------------------------------------------------------- encode

    public static byte[] encode(ListsState s) {
        Map<String, Integer> index = new LinkedHashMap<>();
        for (ListsState.Membership m : s.memberships) intern(index, m.proxyId);
        for (ListsState.ProxyMeta p : s.proxies.values()) intern(index, p.proxyId);

        Out o = new Out();
        o.raw('P'); o.raw('L'); o.raw(VERSION);
        o.varint(index.size());
        for (String id : index.keySet()) o.bytes(id);
        o.varint(s.lists.size());
        for (ListsState.ListInfo l : s.lists) {
            o.str(1, l.id); o.str(2, l.title); o.str(3, l.sourceType); o.str(4, l.sourceValue); o.str(5, l.gate);
            o.num(6, l.updateIntervalHours); o.bool(7, l.autoSwitch); o.bool(8, l.preferSponsored);
            o.str(9, l.etag); o.str(10, l.lastModified); o.num(11, l.lastUpdatedAt); o.num(12, l.lastAttemptAt);
            o.str(13, l.lastError); o.num(14, l.failStreak); o.str(15, l.providerTitle); o.str(16, l.providerChannel);
            o.str(17, l.announce); o.str(18, l.testedFrom); o.str(19, l.reportBot); o.str(20, l.promoteBot);
            o.str(21, l.supportUrl); o.num(22, l.expireAtSec); o.bool(23, l.personal); o.bool(24, l.curatorVerified);
            o.num(25, l.verifiedAt);
            for (String m : l.mirrors) o.str(26, m);
            o.num(27, l.metaUpdateIntervalHours);
            o.num(28, l.retryNotBefore);
            o.num(29, l.updateIntervalMinutes); o.bool(30, l.autoUpdate);
            for (String d : l.deleted) o.str(31, d);
            o.str(32, l.curatorChannel); o.str(33, l.curatorUrl); o.str(34, l.curatorVerifiedBy);
            o.num(35, l.curatorCheckedAt); o.bool(36, l.curatorCheckFailed); o.str(37, l.curatorPostedBy);
            o.end();
        }
        o.varint(s.memberships.size());
        for (ListsState.Membership m : s.memberships) {
            o.ref(1, index.get(m.proxyId)); o.str(2, m.listId); o.str(3, m.providerName); o.str(4, m.providerChannel);
            o.str(5, m.country); o.num(6, m.position); o.num(7, m.placementRank); o.num(8, m.placementFromSec);
            o.num(9, m.placementUntilSec); o.str(10, m.placementSponsor);
            o.end();
        }
        o.varint(s.proxies.size());
        for (ListsState.ProxyMeta p : s.proxies.values()) {
            o.ref(1, index.get(p.proxyId)); o.str(2, p.customName); o.bool(3, p.pinned); o.bool(4, p.removedFromList);
            o.num(5, p.failStreak); o.num(6, p.lastOkAt); o.num(7, p.lastCheckAt); o.num(8, p.lastGoodLatencyMs, -1);
            o.str(9, p.sponsorPeer);
            o.end();
        }
        return o.toByteArray();
    }

    private static void intern(Map<String, Integer> index, String id) {
        if (id == null) throw new IllegalArgumentException("proxy id is null");
        if (!index.containsKey(id)) index.put(id, index.size());
    }

    // ---------------------------------------------------------------- decode

    /** @return the state, or null if the bytes are not a supported, intact encoding. */
    public static ListsState decode(byte[] data) {
        try {
            In in = new In(data);
            if (in.raw() != 'P' || in.raw() != 'L') return null;
            if (in.raw() != VERSION) return null;            // a future major version: keep defaults, touch nothing
            int n = in.count();
            List<String> ids = new ArrayList<>(n);
            for (int i = 0; i < n; i++) ids.add(in.bytes());
            ListsState s = new ListsState();
            n = in.count();
            for (int i = 0; i < n; i++) {
                ListsState.ListInfo l = new ListsState.ListInfo();
                for (int tag; (tag = in.tag()) != 0; ) {
                    switch (tag) {
                        case 1: l.id = in.str(); break;
                        case 2: l.title = in.str(); break;
                        case 3: l.sourceType = in.str(); break;
                        case 4: l.sourceValue = in.str(); break;
                        case 5: l.gate = in.str(); break;
                        case 6: l.updateIntervalHours = in.int32(); break;
                        case 7: l.autoSwitch = in.bool(); break;
                        case 8: l.preferSponsored = in.bool(); break;
                        case 9: l.etag = in.str(); break;
                        case 10: l.lastModified = in.str(); break;
                        case 11: l.lastUpdatedAt = in.num(); break;
                        case 12: l.lastAttemptAt = in.num(); break;
                        case 13: l.lastError = in.str(); break;
                        case 14: l.failStreak = in.int32(); break;
                        case 15: l.providerTitle = in.str(); break;
                        case 16: l.providerChannel = in.str(); break;
                        case 17: l.announce = in.str(); break;
                        case 18: l.testedFrom = in.str(); break;
                        case 19: l.reportBot = in.str(); break;
                        case 20: l.promoteBot = in.str(); break;
                        case 21: l.supportUrl = in.str(); break;
                        case 22: l.expireAtSec = in.num(); break;
                        case 23: l.personal = in.bool(); break;
                        case 24: l.curatorVerified = in.bool(); break;
                        case 25: l.verifiedAt = in.num(); break;
                        case 26: l.mirrors.add(in.str()); break;
                        case 27: l.metaUpdateIntervalHours = in.int32(); break;
                        case 28: l.retryNotBefore = in.num(); break;
                        case 29: l.updateIntervalMinutes = in.int32(); break;
                        case 30: l.autoUpdate = in.bool(); break;
                        case 31: l.deleted.add(in.str()); break;
                        case 32: l.curatorChannel = in.str(); break;
                        case 33: l.curatorUrl = in.str(); break;
                        case 34: l.curatorVerifiedBy = in.str(); break;
                        case 35: l.curatorCheckedAt = in.num(); break;
                        case 36: l.curatorCheckFailed = in.bool(); break;
                        case 37: l.curatorPostedBy = in.str(); break;
                        default: in.skip(); break;
                    }
                }
                if (l.id == null) return null;
                s.lists.add(l);
            }
            n = in.count();
            for (int i = 0; i < n; i++) {
                ListsState.Membership m = new ListsState.Membership();
                for (int tag; (tag = in.tag()) != 0; ) {
                    switch (tag) {
                        case 1: m.proxyId = ids.get(in.int32()); break;
                        case 2: m.listId = in.str(); break;
                        case 3: m.providerName = in.str(); break;
                        case 4: m.providerChannel = in.str(); break;
                        case 5: m.country = in.str(); break;
                        case 6: m.position = in.int32(); break;
                        case 7: m.placementRank = in.int32(); break;
                        case 8: m.placementFromSec = in.num(); break;
                        case 9: m.placementUntilSec = in.num(); break;
                        case 10: m.placementSponsor = in.str(); break;
                        default: in.skip(); break;
                    }
                }
                if (m.proxyId == null || m.listId == null) return null;
                s.memberships.add(m);
            }
            n = in.count();
            for (int i = 0; i < n; i++) {
                ListsState.ProxyMeta p = new ListsState.ProxyMeta();
                for (int tag; (tag = in.tag()) != 0; ) {
                    switch (tag) {
                        case 1: p.proxyId = ids.get(in.int32()); break;
                        case 2: p.customName = in.str(); break;
                        case 3: p.pinned = in.bool(); break;
                        case 4: p.removedFromList = in.bool(); break;
                        case 5: p.failStreak = in.int32(); break;
                        case 6: p.lastOkAt = in.num(); break;
                        case 7: p.lastCheckAt = in.num(); break;
                        case 8: p.lastGoodLatencyMs = in.num(); break;
                        case 9: p.sponsorPeer = in.str(); break;
                        default: in.skip(); break;
                    }
                }
                if (p.proxyId == null) return null;
                s.proxies.put(p.proxyId, p);
            }
            return in.atEnd() ? s : null;
        } catch (RuntimeException corrupt) {                  // truncated / malformed: never crash the app
            return null;
        }
    }

    // ---------------------------------------------------------------- primitives

    private static final class Out {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream(1024);

        void raw(int v) { b.write(v); }

        void varint(long v) {                                 // unsigned LEB128
            while ((v & ~0x7FL) != 0) { b.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; }
            b.write((int) v);
        }

        void bytes(String v) {
            byte[] bytes = v.getBytes(StandardCharsets.UTF_8);
            varint(bytes.length); b.write(bytes, 0, bytes.length);
        }

        void str(int tag, String v) {
            if (v == null) return;                           // absent fields are simply not written
            b.write(tag); bytes(v);
        }

        void num(int tag, long v) { num(tag, v, 0); }

        /** Written only when it differs from the field's default, so decode restores exactly what was encoded. */
        void num(int tag, long v, long dflt) {
            if (v == dflt) return;
            field(tag, (v << 1) ^ (v >> 63));                 // zigzag: small negative numbers stay short
        }

        /** An index into the identity table: always written, 0 included. */
        void ref(int tag, int index) { field(tag, (long) index << 1); }

        private void field(int tag, long zigzag) {
            int len = 1;
            for (long x = zigzag >>> 7; x != 0; x >>>= 7) len++;
            b.write(tag); varint(len); varint(zigzag);
        }

        void bool(int tag, boolean v) {
            b.write(tag); varint(1); b.write(v ? 1 : 0);
        }

        void end() { b.write(0); }

        byte[] toByteArray() { return b.toByteArray(); }
    }

    private static final class In {
        private final byte[] d;
        private int p;
        private int lastLength;

        In(byte[] d) { this.d = d; }

        int raw() { if (p >= d.length) throw new IllegalStateException("eof"); return d[p++] & 0xFF; }

        long varint() {
            long v = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                int x = raw();
                v |= (long) (x & 0x7F) << shift;
                if ((x & 0x80) == 0) return v;
            }
            throw new IllegalStateException("varint too long");
        }

        int count() {
            long n = varint();
            if (n < 0 || n > MAX_RECORDS) throw new IllegalStateException("too many records");
            return (int) n;
        }

        private int length() {
            long len = varint();
            if (len < 0 || len > d.length - p) throw new IllegalStateException("bad length");
            return (int) len;
        }

        String bytes() {
            int len = length();
            String s = new String(d, p, len, StandardCharsets.UTF_8);
            p += len;
            return s;
        }

        int tag() {
            int t = raw();
            if (t == 0) return 0;
            lastLength = length();
            return t;
        }

        String str() { String s = new String(d, p, lastLength, StandardCharsets.UTF_8); p += lastLength; return s; }

        long num() {
            int end = p + lastLength;
            long zigzag = varint();
            if (p != end) throw new IllegalStateException("bad number");
            return (zigzag >>> 1) ^ -(zigzag & 1);
        }

        int int32() {
            long v = num();
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) throw new IllegalStateException("int overflow");
            return (int) v;
        }

        boolean bool() {
            if (lastLength != 1) throw new IllegalStateException("bad bool");
            return d[p++] != 0;
        }

        void skip() { p += lastLength; }

        boolean atEnd() { return p == d.length; }
    }
}
