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

    @Test public void appIdentitiesInOrderWithDuplicates() {
        List<String> members = Arrays.asList(id("a.x"), id("b.x"));
        Map<String, Set<String>> listsOf = new HashMap<>();
        listsOf.put(id("a.x"), set("L"));
        listsOf.put(id("b.x"), set("L", ListMerger.MY_PROXIES));   // the user also added it: never deleted by a list
        ListMerger.Plan p = ListMerger.planIds("L", members, Arrays.asList(id("c.x"), id("a.x"), id("c.x")), listsOf, set(), null);
        assertEquals(Collections.singletonList(id("c.x")), p.add);
        assertEquals(Collections.singletonList(id("a.x")), p.keep);
        assertEquals(Collections.singletonList(id("b.x")), p.drop);
        assertTrue(p.delete.isEmpty() && p.moveToMyProxies.isEmpty());
        assertTrue(ListMerger.planIds("L", members, Collections.<String>emptyList(), listsOf, set(), null).noop);
    }

    @Test public void removingAListKeepsSharedPinnedAndCurrent() {
        List<String> members = Arrays.asList(id("a.x"), id("b.x"), id("c.x"), id("d.x"));
        Map<String, Set<String>> listsOf = new HashMap<>();
        for (String m : members) listsOf.put(m, set("L"));
        listsOf.put(id("b.x"), set("L", ListMerger.MY_PROXIES));
        ListMerger.Plan p = ListMerger.planRemoval("L", members, listsOf, set(id("c.x")), id("d.x"));
        assertEquals(members, p.drop);
        assertEquals(Collections.singletonList(id("a.x")), p.delete);
        assertEquals(Arrays.asList(id("c.x"), id("d.x")), p.moveToMyProxies);
        assertTrue(p.add.isEmpty() && p.keep.isEmpty() && !p.noop);
    }

    private static List<String> ids(String... hosts) {
        List<String> out = new java.util.ArrayList<>();
        for (String h : hosts) out.add(id(h));
        return out;
    }

    @Test public void capLetsAnUpdateReplaceWhatItDrops() {
        // At the cap (total 1000), a list that swaps two of its proxies for two new ones: the two it deletes make room.
        Set<String> known = new HashSet<>(ids("a.x", "b.x", "c.x"));
        ListMerger.Capped c = ListMerger.capNew(ids("a.x", "n1.x", "n2.x"), known, 1000, 2, 1000);
        assertEquals(ids("a.x", "n1.x", "n2.x"), c.fresh);
        assertEquals(0, c.skipped);
    }

    @Test public void capAddsNewOnesInOrderWhileTheyFitAndKeepsKnownOnes() {
        Set<String> known = new HashSet<>(ids("a.x", "b.x"));
        // 997 stored, nothing deleted: room for 3 of the 5 new entries, the first ones in the document.
        ListMerger.Capped c = ListMerger.capNew(ids("n1.x", "a.x", "n2.x", "n3.x", "b.x", "n4.x", "n5.x"), known, 997, 0, 1000);
        assertEquals(ids("n1.x", "a.x", "n2.x", "n3.x", "b.x"), c.fresh);
        assertEquals(2, c.skipped);
        // Under the cap: everything; duplicates keep their first position.
        c = ListMerger.capNew(ids("n1.x", "a.x", "n1.x"), known, 10, 0, 1000);
        assertEquals(ids("n1.x", "a.x"), c.fresh);
        assertEquals(0, c.skipped);
    }

    @Test public void capNeverEvictsWhenNothingLeaves() {
        Set<String> known = new HashSet<>(ids("a.x"));
        // At the cap and the dropped entries stay (in another list, pinned or in use): no new entry fits.
        ListMerger.Capped c = ListMerger.capNew(ids("n1.x", "a.x"), known, 1000, 0, 1000);
        assertEquals(ids("a.x"), c.fresh);
        assertEquals(1, c.skipped);
        // Over the cap already (proxies added by hand are not capped): still none, and an all-new document is empty,
        // which planIds treats as "nothing usable": the list keeps what it has.
        c = ListMerger.capNew(ids("n1.x", "n2.x"), known, 1005, 0, 1000);
        assertTrue(c.fresh.isEmpty());
        assertEquals(2, c.skipped);
        assertTrue(ListMerger.planIds("L", ids("a.x"), c.fresh, new HashMap<String, Set<String>>(), set(), null).noop);
    }

    @Test public void unusableDocumentChangesNothing() throws Exception {
        ListDocument empty = ListDocumentParser.parse("<html>portal</html>".getBytes(StandardCharsets.UTF_8), null);
        ListMerger.Plan p = ListMerger.plan("L", Arrays.asList(id("a.x")), empty, new HashMap<String, Set<String>>(), set(), null);
        assertTrue(p.noop);
        assertTrue(p.drop.isEmpty() && p.delete.isEmpty() && p.add.isEmpty());
    }
}
