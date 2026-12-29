package org.telegram.messenger;

import android.app.Activity;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Base64;

import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.ListMerger;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyLink;
import org.telegram.utils.proxy.lists.StateCodec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Proxy Lists storage (SPEC §5.3): lists, memberships and per-proxy metadata, kept next to Telegram's own
 * "proxy_list" (schema V3), which is never changed in format. Stored as Base64(StateCodec) under
 * "proxy_lists_v1" in "mainconfig". SharedConfig.saveProxyList() writes both keys with ONE editor, so a kill can
 * never leave them disagreeing; {@link #reconcile()} is a second guard for anything else.
 * UI thread only, like SharedConfig.proxyList.
 */
public final class ProxyListsStore {

    public static final String KEY = "proxy_lists_v1";
    private static final String KEY_UNREADABLE = "proxy_lists_v1_unreadable";

    private static ListsState state;

    private ProxyListsStore() {
    }

    private static SharedPreferences preferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("mainconfig", Activity.MODE_PRIVATE);
    }

    /** The state, loaded and reconciled with SharedConfig.proxyList on first use. */
    public static ListsState get() {
        if (state == null) {
            SharedConfig.loadProxyList(); // reconciling against a list that is not loaded yet would drop everything
            state = load();
            reconcile();
            restoreResults();
        }
        return state;
    }

    /**
     * Round 12: each proxy's last check (ProxyMeta, saved by the check scheduler) onto the ProxyInfo fields the rows,
     * the sort and "Connect to the fastest" read. "proxy_list" keeps a ping only from its last save, which checks do
     * not cause: after a restart every proxy of a list showed "Unavailable" until it was checked again, and a check
     * younger than the reuse time is not repeated (emulator run 49167746503, 42-before-pin.png: a whole list red and
     * "No answer", two minutes after it was checked with 98 of 100 answering).
     */
    private static void restoreResults() {
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            final SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
            if (!info.checking) {
                restoreResult(info);
            }
        }
    }

    /** One proxy's last check, onto what its row shows; also while it waits for another one, which may be dropped. */
    static void restoreResult(SharedConfig.ProxyInfo info) {
        final ListsState.ProxyMeta meta = state.proxies.get(identity(info.settings));
        if (meta == null || meta.lastCheckAt <= 0) {
            return;
        }
        final boolean ok = meta.lastOkAt == meta.lastCheckAt && meta.lastGoodLatencyMs > 0;
        info.available = ok;
        info.ping = ok ? meta.lastGoodLatencyMs : 0;
    }

    private static ListsState load() {
        final SharedPreferences preferences = preferences();
        final String stored = preferences.getString(KEY, null);
        ListsState loaded = null;
        if (!TextUtils.isEmpty(stored)) {
            try {
                loaded = StateCodec.decode(Base64.decode(stored, Base64.DEFAULT));
            } catch (IllegalArgumentException e) {
                FileLog.e(e);
            }
            if (loaded == null) {
                // A newer format (after a downgrade) or a damaged value: keep it aside once, start with lists empty.
                // The proxies themselves live in "proxy_list" and are kept; reconcile() puts them in My Proxies.
                FileLog.e("proxy lists: stored state is unreadable, kept aside");
                if (!preferences.contains(KEY_UNREADABLE)) {
                    preferences.edit().putString(KEY_UNREADABLE, stored).apply();
                }
            }
        }
        if (loaded == null) {
            loaded = new ListsState();
        }
        if (loaded.list(ListMerger.MY_PROXIES) == null) {
            final ListsState.ListInfo my = new ListsState.ListInfo();
            my.id = ListMerger.MY_PROXIES;
            loaded.lists.add(0, my);
        }
        return loaded;
    }

    /** Puts the encoded state into the editor that saves "proxy_list", so both are applied together. */
    public static void writeInto(SharedPreferences.Editor editor) {
        get();
        reconcile();
        editor.putString(KEY, Base64.encodeToString(StateCodec.encode(state), Base64.NO_WRAP));
    }

    /** Saves only this state (when "proxy_list" itself did not change). */
    public static void save() {
        final SharedPreferences.Editor editor = preferences().edit();
        writeInto(editor);
        editor.apply();
    }

    /**
     * Makes the state agree with SharedConfig.proxyList: memberships of proxies or lists that no longer exist end,
     * metadata of deleted proxies is dropped, and every proxy without a list belongs to My Proxies (proxies added
     * before this feature, by a tapped link, by hand, or edited into a new identity).
     */
    public static void reconcile() {
        final ListsState s = state;
        if (s == null) {
            return;
        }
        final Set<String> present = new LinkedHashSet<>();
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            present.add(identity(SharedConfig.proxyList.get(i).settings));
        }
        final Set<String> listIds = new HashSet<>();
        for (ListsState.ListInfo l : s.lists) {
            listIds.add(l.id);
        }
        final Set<String> seen = new HashSet<>();
        final Set<String> withMembership = new HashSet<>();
        for (Iterator<ListsState.Membership> it = s.memberships.iterator(); it.hasNext(); ) {
            final ListsState.Membership m = it.next();
            if (!present.contains(m.proxyId) || !listIds.contains(m.listId) || !seen.add(m.listId + '\n' + m.proxyId)) {
                it.remove();
            } else {
                withMembership.add(m.proxyId);
            }
        }
        s.proxies.keySet().retainAll(present);
        for (String id : present) {
            if (!withMembership.contains(id)) {
                final ListsState.Membership m = new ListsState.Membership();
                m.proxyId = id;
                m.listId = ListMerger.MY_PROXIES;
                m.position = -1;
                s.memberships.add(m);
            }
        }
    }

    /**
     * SPEC §5.3 identity, from the app's own normalized settings; the same format as ProxyLink.identity(). Made once: a screen of 300
     * proxies asks for it thousands of times with each check that ends.
     */
    public static String identity(ProxySettings settings) {
        String id = settings.identity;
        if (id == null) {
            settings.identity = id = makeIdentity(settings);
        }
        return id;
    }

    private static String makeIdentity(ProxySettings settings) {
        final ProxyLink.Type type;
        switch (settings.getType()) {
            case SOCKS5:
                type = ProxyLink.Type.SOCKS5;
                break;
            case WEB:
                type = ProxyLink.Type.WEB;
                break;
            default:
                type = ProxyLink.Type.MTPROTO;
                break;
        }
        return ProxyLink.typeName(type) + "|" + settings.getAddress() + "|" + settings.getPort() + "|"
                + settings.getUser() + "|" + settings.getPassword() + "|" + settings.getSecret();
    }

    public static ListsState.Membership membership(String proxyId, String listId) {
        for (ListsState.Membership m : get().memberships) {
            if (m.proxyId.equals(proxyId) && m.listId.equals(listId)) {
                return m;
            }
        }
        return null;
    }

    /**
     * Members of a list, in the source's order (REVIEW R219: they were in the order in which they had joined it, so what an
     * update brought came last, and what the source had moved stayed). Without a source, in the order of joining.
     */
    public static Set<String> membersOf(String listId) {
        final List<ListsState.Membership> members = new ArrayList<>();
        for (ListsState.Membership m : get().memberships) {
            if (m.listId.equals(listId)) {
                members.add(m);
            }
        }
        Collections.sort(members, (a, b) -> Integer.compare(a.position, b.position)); // stable; -1 without a source
        final Set<String> out = new LinkedHashSet<>();
        for (ListsState.Membership m : members) {
            out.add(m.proxyId);
        }
        return out;
    }

    public static Map<String, Set<String>> listsOfProxy() {
        final Map<String, Set<String>> out = new HashMap<>();
        for (ListsState.Membership m : get().memberships) {
            Set<String> lists = out.get(m.proxyId);
            if (lists == null) {
                out.put(m.proxyId, lists = new HashSet<>());
            }
            lists.add(m.listId);
        }
        return out;
    }

    public static Set<String> pinned() {
        final Set<String> out = new HashSet<>();
        for (ListsState.ProxyMeta meta : get().proxies.values()) {
            if (meta.pinned) {
                out.add(meta.proxyId);
            }
        }
        return out;
    }

    public static ListsState.ProxyMeta meta(String proxyId, boolean create) {
        final Map<String, ListsState.ProxyMeta> proxies = get().proxies;
        ListsState.ProxyMeta meta = proxies.get(proxyId);
        if (meta == null && create) {
            meta = new ListsState.ProxyMeta();
            meta.proxyId = proxyId;
            proxies.put(proxyId, meta);
        }
        return meta;
    }

    /** Adds the membership if missing; returns it either way. */
    public static ListsState.Membership addMembership(String proxyId, String listId) {
        ListsState.Membership m = membership(proxyId, listId);
        if (m == null) {
            m = new ListsState.Membership();
            m.proxyId = proxyId;
            m.listId = listId;
            m.position = -1;
            get().memberships.add(m);
        }
        return m;
    }

    public static void removeMembership(String proxyId, String listId) {
        for (Iterator<ListsState.Membership> it = get().memberships.iterator(); it.hasNext(); ) {
            final ListsState.Membership m = it.next();
            if (m.proxyId.equals(proxyId) && m.listId.equals(listId)) {
                it.remove();
            }
        }
    }

    /** SharedConfig.proxyList indexed by identity (first one wins if the user created duplicates by editing). */
    public static Map<String, SharedConfig.ProxyInfo> proxiesById() {
        final Map<String, SharedConfig.ProxyInfo> out = new LinkedHashMap<>();
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            final SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
            final String id = identity(info.settings);
            if (!out.containsKey(id)) {
                out.put(id, info);
            }
        }
        return out;
    }
}
