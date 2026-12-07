package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SPEC §5.3: merging a fresh list document into the stored state. Proxies and lists are many-to-many.
 * Pure planning: the caller applies the plan on the UI thread, atomically, and only if the document is usable.
 */
public final class ListMerger {
    private ListMerger() {}

    /** The list that holds manually added proxies (and proxies kept after their lists dropped them). */
    public static final String MY_PROXIES = "my";

    public static final class Plan {
        /** Proxy identities that gain a membership in this list (new proxies, or proxies known from other lists). */
        public final List<String> add = new ArrayList<>();
        /** Identities that stay members (provider fields and position are refreshed). */
        public final List<String> keep = new ArrayList<>();
        /** Identities whose membership in this list ends. */
        public final List<String> drop = new ArrayList<>();
        /** Dropped identities with no list left that are deleted. */
        public final List<String> delete = new ArrayList<>();
        /** Dropped identities with no list left that survive in My Proxies (pinned or current), marked "removed from list". */
        public final List<String> moveToMyProxies = new ArrayList<>();
        /** True if nothing may change (unusable document). */
        public boolean noop;
    }

    /**
     * @param listId          the list being updated
     * @param currentMembers  identities that are members of listId now
     * @param fresh           the usable document's entries (identities in document order)
     * @param listsOfProxy    identity → ids of all lists it is a member of now (including listId)
     * @param pinned          identities the user pinned
     * @param currentProxy    identity of the proxy in use, or null
     */
    public static Plan plan(String listId, Collection<String> currentMembers, ListDocument fresh,
                            Map<String, Set<String>> listsOfProxy, Set<String> pinned, String currentProxy) {
        if (fresh == null || !fresh.isUsable()) {
            Plan plan = new Plan();
            plan.noop = true;                                      // a bad or empty response changes nothing
            return plan;
        }
        List<String> ids = new ArrayList<>(fresh.entries.size());
        for (ListDocument.Entry e : fresh.entries) ids.add(e.identity());
        return planIds(listId, currentMembers, ids, listsOfProxy, pinned, currentProxy);
    }

    /**
     * The form the app uses: identities computed by the app itself from its own proxy settings (on Android,
     * ProxySettings: IDN hosts, WEB normalization), in document order. Duplicates keep their first position.
     * An empty list means "nothing usable" and changes nothing, like an unusable document.
     */
    public static Plan planIds(String listId, Collection<String> currentMembers, List<String> freshInOrder,
                               Map<String, Set<String>> listsOfProxy, Set<String> pinned, String currentProxy) {
        Plan plan = new Plan();
        if (freshInOrder == null || freshInOrder.isEmpty()) {
            plan.noop = true;
            return plan;
        }
        Set<String> freshIds = new LinkedHashSet<>(freshInOrder);
        Set<String> members = new LinkedHashSet<>(currentMembers);
        for (String id : freshIds) {
            if (members.contains(id)) plan.keep.add(id); else plan.add.add(id);
        }
        for (String id : members) {
            if (freshIds.contains(id)) continue;
            drop(plan, id, listId, listsOfProxy, pinned, currentProxy);
        }
        return plan;
    }

    /**
     * Removing a whole list (the user deletes it): every membership ends, with the same rules as an entry that left
     * the source. Proxies that are also in another list stay; pinned and current ones move to My Proxies.
     */
    public static Plan planRemoval(String listId, Collection<String> currentMembers,
                                   Map<String, Set<String>> listsOfProxy, Set<String> pinned, String currentProxy) {
        Plan plan = new Plan();
        for (String id : new LinkedHashSet<>(currentMembers)) drop(plan, id, listId, listsOfProxy, pinned, currentProxy);
        return plan;
    }

    private static void drop(Plan plan, String id, String listId, Map<String, Set<String>> listsOfProxy,
                             Set<String> pinned, String currentProxy) {
        plan.drop.add(id);
        Set<String> lists = listsOfProxy.containsKey(id) ? listsOfProxy.get(id) : Collections.<String>emptySet();
        for (String l : lists) {
            if (!l.equals(listId)) return;                         // still in another list: it stays
        }
        if (pinned.contains(id) || id.equals(currentProxy)) plan.moveToMyProxies.add(id);
        else plan.delete.add(id);
    }
}
