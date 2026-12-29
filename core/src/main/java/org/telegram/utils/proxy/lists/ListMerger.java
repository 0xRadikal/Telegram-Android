package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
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
        /**
         * Round 12: pinned members the source no longer has. They stay in this list, marked "removed from list": a pin
         * means "keep it here" (before, they moved to My Proxies and the owner found them gone from the list).
         */
        public final List<String> keepPinned = new ArrayList<>();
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
            if (pinned.contains(id)) {
                plan.keepPinned.add(id);                           // round 12: a pinned proxy stays where it was pinned
                continue;
            }
            drop(plan, id, listId, listsOfProxy, pinned, currentProxy);
        }
        return plan;
    }

    /**
     * Round 12: a list's entries without the proxies the user deleted from it (ListInfo.deleted), so its updates do
     * not bring them back. Order is kept; the input is not changed.
     */
    public static List<String> withoutDeleted(List<String> freshInOrder, Set<String> deleted) {
        if (deleted == null || deleted.isEmpty()) return freshInOrder;
        List<String> out = new ArrayList<>(freshInOrder.size());
        for (String id : freshInOrder) {
            if (!deleted.contains(id)) out.add(id);
        }
        return out;
    }

    /** The entries an update may apply under the total cap, and how many new ones did not fit (SPEC §5.2). */
    public static final class Capped {
        /** Identities to apply, in document order: every known one, and the new ones that fit. */
        public final List<String> fresh;
        /** New entries left out because the total cap was reached. */
        public final int skipped;

        Capped(List<String> fresh, int skipped) {
            this.fresh = fresh;
            this.skipped = skipped;
        }
    }

    /**
     * SPEC §5.2: an update adds new proxies only while the total stays within the cap. The proxies the same update
     * deletes (entries it drops that are in no other list, not pinned and not in use) make room first, since they
     * leave anyway; new entries then fit in document order. Known entries always stay, and nothing else is evicted
     * to make room. Duplicates keep their first position, as in {@link #planIds}.
     *
     * @param freshInOrder the document's identities, in order
     * @param known        identities stored now, in any list
     * @param total        how many proxies are stored now
     * @param deleted      how many of them this update deletes ({@link Plan#delete} for the same document)
     * @param cap          the total cap
     */
    public static Capped capNew(List<String> freshInOrder, Set<String> known, int total, int deleted, int cap) {
        int room = cap - (total - deleted);
        List<String> out = new ArrayList<>(freshInOrder.size());
        Set<String> seen = new HashSet<>();
        int skipped = 0;
        for (String id : freshInOrder) {
            if (!seen.add(id)) continue;
            if (known.contains(id)) {
                out.add(id);
            } else if (room > 0) {
                out.add(id);
                room--;
            } else {
                skipped++;
            }
        }
        return new Capped(out, skipped);
    }

    /**
     * Removing a whole list (the user deletes it): every membership ends. Proxies that are also in another list stay;
     * pinned and current ones move to My Proxies (here a pinned one cannot stay where it was: the list is gone).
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
