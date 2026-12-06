package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public class ListMergerTest {

    private static String id(String host) {
        return "mtproto|" + host + "|443|||00";
    }

    private static ListDocument doc(String... hosts) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String h : hosts) sb.append("tg://proxy?server=").append(h).append("&port=443&secret=00\n");
        return ListDocumentParser.parse(sb.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private static Set<String> set(String... s) {
        return new HashSet<>(Arrays.asList(s));
    }

    @Test public void addKeepDropDeleteAndKeepPinnedOrCurrent() throws Exception {
        List<String> members = Arrays.asList(id("a.x"), id("b.x"), id("c.x"), id("d.x"), id("e.x"));
        Map<String, Set<String>> listsOf = new HashMap<>();
        for (String m : members) listsOf.put(m, set("L"));
        listsOf.put(id("e.x"), set("L", "Other"));                 // also in another list
        ListMerger.Plan p = ListMerger.plan("L", members, doc("a.x", "f.x"), listsOf, set(id("c.x")), id("d.x"));
        assertEquals(Collections.singletonList(id("f.x")), p.add);
        assertEquals(Collections.singletonList(id("a.x")), p.keep);
        assertEquals(Arrays.asList(id("b.x"), id("c.x"), id("d.x"), id("e.x")), p.drop);
        assertEquals(Collections.singletonList(id("b.x")), p.delete);
        assertEquals(Arrays.asList(id("c.x"), id("d.x")), p.moveToMyProxies); // pinned and current survive
    }

    @Test public void unusableDocumentChangesNothing() throws Exception {
        ListDocument empty = ListDocumentParser.parse("<html>portal</html>".getBytes(StandardCharsets.UTF_8), null);
        ListMerger.Plan p = ListMerger.plan("L", Arrays.asList(id("a.x")), empty, new HashMap<String, Set<String>>(), set(), null);
        assertTrue(p.noop);
        assertTrue(p.drop.isEmpty() && p.delete.isEmpty() && p.add.isEmpty());
    }
}
