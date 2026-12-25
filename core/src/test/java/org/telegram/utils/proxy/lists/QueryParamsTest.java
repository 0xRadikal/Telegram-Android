package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.Map;
import org.junit.Test;

/** Semantics of android.net.Uri.getQueryParameter (AOSP Uri.java parseQuery + getQueryParameter). */
public class QueryParamsTest {

    @Test public void firstOccurrenceWins() {
        assertEquals("a", QueryParams.parse("name=a&name=b").get("name"));
    }

    @Test public void plusIsSpaceAndPercentPlusIsPlus() {
        Map<String, String> p = QueryParams.parse("a=x+y&b=x%2By");
        assertEquals("x y", p.get("a"));
        assertEquals("x+y", p.get("b"));
    }

    @Test public void queryEndsAtFirstHash() {
        // A raw '#' inside a value cuts everything after it, like AOSP Uri (SPEC §8): secret is lost.
        Map<String, String> p = QueryParams.parse("server=1.2.3.4&port=443&name=Fast #1&secret=ee00");
        assertEquals("Fast ", p.get("name"));
        assertFalse(p.containsKey("secret"));
    }

    @Test public void utf8AndEmoji() {
        assertEquals("🇳🇱 Amsterdam #1",
                QueryParams.parse("name=%F0%9F%87%B3%F0%9F%87%B1%20Amsterdam%20%231").get("name"));
    }

    @Test public void invalidEscapesStayLiteral() {
        assertEquals("100%", QueryParams.decode("100%"));
        assertEquals("%G1", QueryParams.decode("%G1"));
        assertEquals("�", QueryParams.decode("%FF"));
    }

    @Test public void encodeRoundTrip() {
        String name = "🇩🇪 Fast #1 & co+";
        String enc = QueryParams.encode(name);
        assertFalse(enc.contains(" ") || enc.contains("#") || enc.contains("&") || enc.contains("+"));
        assertEquals(name, QueryParams.decode(enc));
    }

    @Test public void emptyAndBareNames() {
        Map<String, String> p = QueryParams.parse("a&b=&=c");
        assertEquals("", p.get("a"));
        assertEquals("", p.get("b"));
        assertFalse(p.containsKey(""));
    }
}
