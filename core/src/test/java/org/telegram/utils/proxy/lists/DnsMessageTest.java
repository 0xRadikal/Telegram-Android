package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.Test;

public class DnsMessageTest {

    private static byte[] hex(String s) {
        final byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private static final List<String> NONE = Collections.emptyList();
    // Taken from the providers on 2026-12-25.
    private static final String ONE = "000081800001000200000000036f6e65036f6e65036f6e65036f6e650000010001c00c0001000100013796000401000001c00c0001000100013796000401010101"; // 1.1.1.1
    private static final String ALIAS = "000081800001000200000000037777770667697468756203636f6d0000010001c00c0005000100000d960002c010c010000100010000003c00048c527903"; // 8.8.8.8
    private static final String SPELLED_OUT = "000081800001000200000001037777770667697468756203636f6d0000010001037777770667697468756203636f6d000005000100000cb4000c0667697468756203"
            + "636f6d000667697468756203636f6d00000100010000000900048c5279040000290200000000000000"; // 185.222.222.222: no pointers, and an OPT record
    private static final String NO_SUCH_NAME = "0000818000010000000100000c6e6f2d737563682d6e616d65076578616d706c6503636f6d0000010001c0190006000100000708003207656c6c696f7474026e730a636c6f"
            + "7564666c617265c02103646e73c041905f1895000027100000096000093a8000000708";

    @Test public void realAnswers() {
        assertEquals(Arrays.asList("1.0.0.1", "1.1.1.1"), DnsMessage.addresses(hex(ONE)));
        assertEquals("behind an alias", Collections.singletonList("140.82.121.3"), DnsMessage.addresses(hex(ALIAS)));
        assertEquals(Collections.singletonList("140.82.121.4"), DnsMessage.addresses(hex(SPELLED_OUT)));
        assertEquals("there is no such name", NONE, DnsMessage.addresses(hex(NO_SUCH_NAME)));
    }

    @Test public void theQuestion() {
        assertArrayEquals(hex("00000100000100000000000003777777076578616d706c6503636f6d0000010001"), DnsMessage.question("www.Example.com."));
        assertEquals("the example of RFC 8484, 4.1.1", "AAABAAABAAAAAAAAA3d3dwdleGFtcGxlA2NvbQAAAQAB", DnsMessage.parameter(DnsMessage.question("www.example.com")));
        assertEquals("AAABAAABAAAAAAAAAWEAAAEAAQ", DnsMessage.parameter(DnsMessage.question("a")));
        assertEquals("the other alphabet, and no padding", "-_8", DnsMessage.parameter(new byte[] {(byte) 0xfb, (byte) 0xff}));
    }

    @Test public void noNamesOfDns() {
        final StringBuilder label = new StringBuilder(), name = new StringBuilder();
        for (int i = 0; i < 63; i++) label.append('a');
        assertNotNull(DnsMessage.question(label + ".example"));
        assertNull(DnsMessage.question(label + "a.example"));
        for (int i = 0; i < 127; i++) name.append("a.");
        assertNotNull("253 characters", DnsMessage.question(name.substring(0, 253)));
        assertNull(DnsMessage.question(name.substring(0, 253) + ".a"));
        for (String s : new String[] {"", ".", "a..b", ".a", "a b", "a\u0000b", "\u067e\u0631\u0648\u06a9\u0633\u06cc.ir"}) assertNull(s, DnsMessage.question(s));
    }

    @Test public void troubleIsNoAnswer() {
        assertNull(DnsMessage.addresses(null));
        assertNull(DnsMessage.addresses(new byte[0]));
        assertNull(DnsMessage.addresses("<html><body>403</body></html>".getBytes()));
        final byte[] m = hex(ONE);
        m[3] = (byte) 0x82;
        assertNull("SERVFAIL", DnsMessage.addresses(m));
        m[3] = (byte) 0x85;
        assertNull("REFUSED", DnsMessage.addresses(m));
        assertNull("a question", DnsMessage.addresses(DnsMessage.question("example.com")));
    }

    /** Cut anywhere, or with any byte wrong: never an exception, and no address out of nowhere longer than the message. */
    @Test public void brokenMessages() {
        for (String s : new String[] {ONE, ALIAS, SPELLED_OUT, NO_SUCH_NAME}) {
            final byte[] m = hex(s);
            for (int n = 0; n < m.length; n++) DnsMessage.addresses(Arrays.copyOf(m, n));
            assertNull("the last address is cut", s.equals(ONE) ? DnsMessage.addresses(Arrays.copyOf(m, m.length - 1)) : null);
            final Random r = new Random(7);
            for (int i = 0; i < 20_000; i++) {
                final byte[] b = m.clone();
                for (int k = r.nextInt(4); k >= 0; k--) b[r.nextInt(b.length)] = (byte) r.nextInt(256);
                DnsMessage.addresses(b);
            }
        }
    }

    @Test public void otherRecordsAreNoAddresses() {
        final byte[] v6 = hex("0000818000010001000000000161000001" + "0001" + "c00c001c00010000003c00102a000000000000000000000000000001");
        assertEquals("AAAA", NONE, DnsMessage.addresses(v6));
        final byte[] chaos = hex("0000818000010001000000000161000001" + "0001" + "c00c000100030000003c000401020304");
        assertEquals("another class than the internet's", NONE, DnsMessage.addresses(chaos));
        final byte[] twice = hex("0000818000010002000000000161000001" + "0001" + "c00c000100010000003c000401020304" + "c00c000100010000003c000401020304");
        assertEquals(Collections.singletonList("1.2.3.4"), DnsMessage.addresses(twice));
    }
}
