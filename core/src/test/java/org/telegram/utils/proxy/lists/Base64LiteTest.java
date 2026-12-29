package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class Base64LiteTest {

    @Test public void standardUrlSafeAndPadding() {
        byte[] expected = {(byte) 0xFB, (byte) 0xFF, 0x3E};
        assertArrayEquals(expected, Base64Lite.decode("+/8+"));
        assertArrayEquals(expected, Base64Lite.decode("-_8-"));
        assertEquals("hello", new String(Base64Lite.decode("aGVsbG8="), StandardCharsets.UTF_8));
        assertEquals("hello", new String(Base64Lite.decode("aGVs\nbG8"), StandardCharsets.UTF_8));
    }

    @Test public void invalidInputs() {
        assertNull(Base64Lite.decode("a"));          // length mod 4 == 1
        assertNull(Base64Lite.decode("ab=c"));       // data after padding
        assertNull(Base64Lite.decode("ab*c"));
    }

    @Test public void looksLikeBase64() {
        assertTrue(Base64Lite.looksLikeBase64("dGc6Ly9wcm94eT9zZXJ2ZXI9aA=="));
        assertFalse(Base64Lite.looksLikeBase64("tg://proxy?server=h"));
        assertTrue(Base64Lite.looksLikeBase64("838619267a919dacbdef5e65f34a1043")); // hex looks like base64: the parser falls back
    }

    @Test public void encodeUrlNoPadding() {
        assertEquals("-_8-", Base64Lite.encodeUrlNoPadding(new byte[] {(byte) 0xFB, (byte) 0xFF, 0x3E}));
        assertEquals("aGVsbG8", Base64Lite.encodeUrlNoPadding("hello".getBytes(StandardCharsets.UTF_8)));
    }
}
