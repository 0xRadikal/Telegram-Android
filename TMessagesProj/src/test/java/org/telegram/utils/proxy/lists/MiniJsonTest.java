package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import org.junit.Test;

public class MiniJsonTest {

    @Test public void basicValues() throws Exception {
        Map<?, ?> m = (Map<?, ?>) MiniJson.parse("{\"a\":1,\"b\":2.5,\"c\":\"x\\u00e9\\n\",\"d\":[true,false,null],\"e\":{}}");
        assertEquals(1L, m.get("a"));
        assertEquals(2.5, (Double) m.get("b"), 0);
        assertEquals("xé\n", m.get("c"));
        List<?> d = (List<?>) m.get("d");
        assertEquals(Boolean.TRUE, d.get(0));
        assertSame(MiniJson.NULL, d.get(2));
    }

    @Test public void surrogatePairEscapes() throws Exception {
        assertEquals("🇩", MiniJson.parse("\"\\ud83c\\udde9\""));
    }

    @Test public void duplicateKeyFirstWins() throws Exception {
        assertEquals(1L, ((Map<?, ?>) MiniJson.parse("{\"k\":1,\"k\":2}")).get("k"));
    }

    @Test public void deepNestingIsRejectedWithoutStackOverflow() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200_000; i++) sb.append('[');
        try {
            MiniJson.parse(sb.toString());
            fail();
        } catch (MiniJson.ParseException expected) {
            assertTrue(expected.getMessage().contains("nesting"));
        }
    }

    @Test public void strictness() {
        for (String bad : new String[] {"{\"a\":1,}", "[1,]", "{a:1}", "01", "1.", "[1] x", "\"\u0001\"", "{\"a\" 1}", "tru"}) {
            try {
                MiniJson.parse(bad);
                fail("accepted: " + bad);
            } catch (MiniJson.ParseException expected) {
                // ok
            }
        }
    }

    @Test public void bigIntegersBecomeDoubles() throws Exception {
        assertTrue(MiniJson.parse("12345678901234567890") instanceof Double);
        assertEquals(-5L, MiniJson.parse("-5"));
    }
}
