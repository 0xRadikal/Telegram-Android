package org.telegram.messenger;

import org.telegram.utils.proxy.SimDns;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.ListsState;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * One random run of the real classes, from its seed alone: a list of proxies of all kinds, some dead, on a network that goes and
 * comes back, while the user opens and closes the proxy screen, scrolls, tests all, checks one, chooses one, leaves the app,
 * and turns Auto-switch on and off. A proxy is dead or alive for the whole run, so that every verdict can be judged. Then the
 * network stays, the user looks at the proxy screen and does nothing, and when nothing is being checked any more:
 * <ul>
 *   <li>every proxy that works says Available, and every dead one that has been checked does not (of those that the user has tested by themselves: "Auto-test proxies");</li>
 *   <li>no row says Checking, and the scheduler keeps nothing of what is over;</li>
 *   <li>with Auto-switch, Telegram is connected if any proxy works;</li>
 *   <li>Auto-switch has left no proxy that works, unless the network had just come back, or it kept dropping;</li>
 *   <li>every Check Now has had one answer, if the screen stayed;</li>
 *   <li>never more checks at once than there are places, and none starts while nobody needs one.</li>
 * </ul>
 * From seed 1,000,000 on there are two lists, whose sources change, are slow or fail, and the user updates them, goes from tab to
 * tab, deletes proxies and takes that back, removes the unavailable ones, restores, pins and saves. Then, after one last Update
 * of both, each list has what its source has, in its order, but for what the user deleted; nobody is there twice or belongs
 * nowhere; and what is stored is what is shown.
 * <p>
 * From seed 1,500,000 on the user also edits proxies in Telegram's form.
 * From seed 2,000,000 on all checks share one thin line (SharedLink: EDGE to GPRS), without outages. There the engine's 10 s
 * are not enough for every working proxy, whatever the app does: how many it calls dead, and how often Auto-switch leaves one
 * that works, is counted, and all other rules hold as before.
 * <p>
 * From seed 3,000,000 on there is the filter of REVIEW R250: through some proxies a connection dies after an exchange or two (they answer
 * a question, and count as dead here), through most after 16 to 21, through the others it lasts. In the end Auto-switch is on one
 * that lasts, if there is one, and it never goes from a lasting one to another, nor to one that is no better.
 */
public final class Fuzz {
    static final int C = ConnectionsManager.ConnectionStateConnected, P = ConnectionsManager.ConnectionStateConnectingToProxy, NONE = ConnectionsManager.ConnectionStateWaitingForNetwork;

    final Random r;
    final long seed;
    final List<String> wrong = new ArrayList<>();
    final Map<String, Boolean> dead = new HashMap<>();
    final Map<String, Long> latency = new HashMap<>();
    /** A dead one that takes the connection: Telegram said connected for a moment (until REVIEW R232). It stays in the runs without {@link #named}: worse than the app. */
    final Map<String, Boolean> silent = new HashMap<>();
    final List<long[]> outages = new ArrayList<>();        // {from, to, 1: no network at all, 0: nothing gets through}
    final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
    boolean engine;
    long calmFrom, lookFrom;
    int running, most;
    String lineWas;
    /** When the checks of the last ten minutes began. */
    final java.util.ArrayDeque<Long> begun = new java.util.ArrayDeque<>();
    boolean inFront = true;
    long idleSince = -1;
    /** How long the quiet part took until nothing was being checked any more, and what there was to do. */
    public static long restMs;
    public static String work;

    final boolean lists, narrow, filter;
    /** Behind the filter: those that answer once and are dead then, and the others whose connection does not last. */
    final java.util.Set<String> once = new java.util.HashSet<>(), later = new java.util.HashSet<>(), closing = new java.util.HashSet<>();
    /** On a thin line: {working proxies, those called dead, switches away from a working one}. */
    public static final int[] thin = new int[3];
    /** Nobody can take a dead proxy's place: {such runs, the most checks in their last ten minutes}. */
    public static final int[] hopeless = new int[2];
    /** ms with a dead proxy while auto-switch might have gone to one that works, and how often; the same with one whose connection breaks off, while one lasts */
    public static final long[] onABadOne = new long[4];
    private int bad;
    /** So many checks a minute at most, in the long run, when nobody can help. */
    static final int MOST_IN_VAIN = 25;

    Fuzz(long seed) {
        this.seed = seed;
        lists = seed >= 1_000_000 && seed < 2_000_000;
        narrow = seed >= 2_000_000 && seed < 3_000_000;
        filter = seed >= 3_000_000;
        r = new Random(seed * 7919 + 17);
    }

    /** Names have up to four addresses, some of them blocked, and DNS is slow, or a part of it is silent or lies (REVIEW R234, R235). */
    boolean named;

    /** All proxies here have names. In two runs of three, and on a thin line, each has one address that DNS gives at once. */
    void names(Collection<String> hosts) {
        final SimDns dns = SimDns.install();
        final Random d = new Random(seed * 104_729 + 5);      // of its own: the runs of old seeds stay what they were
        dns.online = () -> up(AndroidUtilities.now);
        named = !narrow && !filter && d.nextInt(3) == 0;
        if (!named) return;
        final int trouble = d.nextInt(3);                     // 1: the phone's DNS lies about most; 2: secure DNS is silent
        dns.phoneMs = d.nextInt(1_500);
        dns.secureMs = d.nextInt(2_500);
        dns.secureSilent = trouble == 2;
        int n = 0;
        for (String h : hosts) {
            final String[] ips = new String[1 + d.nextInt(4)];
            final int open = d.nextInt(ips.length);
            for (int i = 0; i < ips.length; i++) {
                ips[i] = "198.18." + n + "." + (i + 1);
                if (i != open && d.nextInt(2) == 0) ConnectionsManager.blocked.add(ips[i]);
            }
            n++;
            dns.name(h, ips);
            if (trouble == 1 && d.nextInt(3) > 0) dns.phone.put(h, Collections.singletonList("10.10.34.35"));
        }
        lineWas = "== names with several addresses; DNS: " + new String[] {"tells the truth", "the phone's lies", "secure DNS is silent"}[trouble] + ", " + dns.phoneMs + " and " + dns.secureMs + " ms";
    }

    /** Whether the address that Telegram has been given for this proxy lets it through; without one it asks the phone's DNS. */
    boolean reaches(ProxySettings s) {
        if (!named || s.getType() == ProxySettings.Type.WEB) return true;   // a WEB proxy is opened by its page
        final String h = s.getAddress();
        final String at = h.equals(ConnectionsManager.namedHost) ? ConnectionsManager.namedAddress : "";
        final String ip = at.isEmpty() ? ((SimDns) SimDns.current()).phone.get(h).get(0) : at;
        return !ip.startsWith("10.") && !ConnectionsManager.blocked.contains(ip);
    }

    /** Runs one seed; null if every rule holds, or what is wrong. */
    public static String run(long seed) {
        final Fuzz f = new Fuzz(seed);
        try {
            f.go();
        } catch (Throwable t) {
            final StringBuilder b = new StringBuilder("exception " + t);
            for (int i = 0; i < Math.min(6, t.getStackTrace().length); i++) b.append(" at ").append(t.getStackTrace()[i]);
            f.wrong.add(b.toString());
        }
        return f.wrong.isEmpty() ? null : String.join("\n    ", f.wrong);
    }

    // ------------------------------------------------------------------------------------------------------ the network

    boolean up(long t) {
        for (long[] o : outages) if (t >= o[0] && t < o[1]) return false;
        return true;
    }

    long upSince(long t) {
        long since = 0;
        for (long[] o : outages) if (o[1] <= t) since = Math.max(since, o[1]);
        return since;
    }

    /** When a check that starts now is answered, if the engine's tries go on for its time: the first moment with a whole answer's room. */
    long[] check(ProxySettings s) {
        final long now = AndroidUtilities.now, l = latency.get(s.getAddress());
        final long limit = s.getType() == ProxySettings.Type.WEB ? 30_000 : engine ? 10_000 : 5_000;
        if (!dead.get(s.getAddress()) || once.contains(s.getAddress())) {
            for (long t = now; t + l - now <= limit; t += 250) {
                boolean good = true;
                for (long x = t; x <= t + l && good; x += 250) good = up(x);
                if (good && up(t + l)) return new long[] {t + l - now, Math.max(1, l * (90 + Math.floorMod((now / 250) * 31 + s.getAddress().hashCode(), 21)) / 100)};
            }
        }
        return new long[] {limit, -1};
    }

    // ------------------------------------------------------------------------------------------------------ Telegram

    long tried;            // since when Telegram has tried the proxy in use
    long notices = 3_000;  // so long until it notices that nothing comes any more
    int shown = C;

    /** How long Telegram is left with a dead proxy, or with one whose connection breaks off, though there is a better one. */
    private void howLongOnABadOne(long now) {
        int is = 0;
        if (SharedConfig.proxyRotationEnabled && SharedConfig.currentProxy != null && inFront && up(now) && SharedConfig.isProxyEnabled()) {
            final String h = SharedConfig.currentProxy.settings.getAddress();
            final boolean breaks = later.contains(h) || closing.contains(h);
            if (dead.get(h) || breaks) {
                final java.util.Set<String> off = ProxyListsController.excludedFromAutoSwitch();
                for (SharedConfig.ProxyInfo p : SharedConfig.proxyList) {
                    final String o = p.settings.getAddress();
                    if (!dead.get(o) && reaches(p.settings) && !(breaks && (later.contains(o) || closing.contains(o))) && !off.contains(SimTest.id(p))) is = breaks ? 2 : 1;
                }
            }
        }
        if (is != 0) onABadOne[2 * is - 2] += 250;
        if (is != 0 && is != bad) onABadOne[2 * is - 1]++;
        bad = is;
    }

    void telegram() {
        final long now = AndroidUtilities.now;
        howLongOnABadOne(now);
        SimHttp.down = !up(now);
        final SharedConfig.ProxyInfo cur = SharedConfig.currentProxy;
        int want = shown;
        long[] outage = null;
        for (long[] o : outages) if (now >= o[0] && now < o[1]) outage = o;
        if (outage != null && outage[2] == 1) {
            want = NONE;
        } else if (cur == null) {
            want = C;
        } else {
            final String h = cur.settings.getAddress();
            final boolean works = !dead.get(h) && outage == null && reaches(cur.settings);
            final long since = Math.max(tried, upSince(now));
            if (works) {
                final long lasts = later.contains(h) ? 400L * ConnectionsManager.carries.get(h) + 5_000 : closing.contains(h) ? 9_000 : Long.MAX_VALUE / 4, on = now - since - 2 * latency.get(h);
                if (on >= 0 && on % (lasts + 750) >= lasts) want = P; else if (on >= 0) want = C; else if (shown != C) want = P;
            } else if (dead.get(h)) {
                want = outage == null && silent.get(h) && !named && (now - since) % 14_000 < 2_500 && now - since > 500 ? C : now - tried < 300 && shown == C ? C : P;
            } else if (outage == null) {   // it works, but not at the address that Telegram has
                want = now - tried < 300 && shown == C ? C : P;
            } else if (now - outage[0] >= notices) {
                want = P;
            }
        }
        if (want != shown) {
            shown = want;
            ApplicationLoader.online = want != NONE;
            SimTest.state(now, want);
        }
    }

    // ------------------------------------------------------------------------------------------------------ the user

    /** Every Check Now: {how many answers it had, 1: the screen has been closed since, or the proxy deleted}, and whose it was. */
    final List<String> checkNowOf = new ArrayList<>();
    final List<int[]> checkNow = new ArrayList<>();

    void rows() {
        final int n = Math.min(8, all.size()), from = r.nextInt(all.size() - n + 1);
        SimTest.rowsNow(all.subList(from, from + n));
    }

    /** When the proxy screen was opened, or the user came back to it: it asks for what is older than 15 minutes then, and not again while it stays open. */
    long openedAt;

    void open() {
        if (SimTest.screenOpen) return;
        openedAt = AndroidUtilities.now;
        FileLog.d("== the screen opens");
        SimTest.rows = new ArrayList<>(all.subList(0, Math.min(8, all.size())));
        SimTest.sweep(new ArrayList<>(SharedConfig.proxyList));
        SimTest.screenResumed();
    }

    void close() {
        if (!SimTest.screenOpen) return;
        FileLog.d("== the screen closes");
        SimTest.closeScreen();
        for (int[] c : checkNow) c[1] = 1;
    }

    void act() {
        final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
        if (!inFront) {
            FileLog.d("== the app is back");
            SimTest.resume();
            inFront = true;
            return;
        }
        switch (r.nextInt(lists ? 26 : 12)) {
            case 0: case 1: open(); break;
            case 2: close(); break;
            case 3: if (SimTest.screenOpen) { FileLog.d("== scrolls"); rows(); } break;
            case 4: case 5: open(); FileLog.d("== Test All"); sch.recheck(new ArrayList<>(all), SimTest.rows); break;
            case 6: case 7: {
                open();
                final SharedConfig.ProxyInfo p = all.get(r.nextInt(all.size()));
                FileLog.d("== Check Now " + p);
                final int[] c = {0, 0};
                checkNow.add(c);
                checkNowOf.add(SimTest.id(p));
                sch.checkNow(p, ms -> c[0]++);
                break;
            }
            case 8: {
                final SharedConfig.ProxyInfo p = all.get(r.nextInt(all.size()));
                if (p != SharedConfig.currentProxy) {
                    tried = AndroidUtilities.now;
                    SimTest.userSelects(AndroidUtilities.now, p);
                    ConnectionsManager.nameInUse(p.settings);
                }
                break;
            }
            case 9:
                SharedConfig.proxyRotationEnabled = !SharedConfig.proxyRotationEnabled;
                FileLog.d("== Auto-switch " + (SharedConfig.proxyRotationEnabled ? "on" : "off"));
                ProxyRotationController.onSettingsChanged();
                break;
            case 10: FileLog.d("== leaves the app"); SimTest.leave(); inFront = false; break;
            case 11: open(); FileLog.d("== Update"); sch.checkStale(new ArrayList<>(all)); break;
            default: actOnLists(); break;
        }
    }

    // ------------------------------------------------------------------------------------------------------ two lists

    static final String[] URLS = {"https://example.com/list.txt", "https://two.example.net/two.txt"}, IDS = {"L1", "L2"};
    /** What each source has now. */
    final List<List<String>> docs = new ArrayList<>();
    final List<String> pool = new ArrayList<>();
    final Map<String, ProxySettings> settings = new HashMap<>();
    /** What the user has deleted from each list, but for what came back; and who may be in My Proxies: put there, or pinned or in use once. */
    final List<java.util.Set<String>> deleted = new ArrayList<>();
    final java.util.Set<String> mayBeMine = new java.util.HashSet<>();

    void deleted(List<ProxyListsController.Deleted> d, boolean undo) {
        for (ProxyListsController.Deleted one : d) for (String list : one.blockedIn) {
            if (undo) deleted.get(list.equals("L1") ? 0 : 1).remove(one.id); else deleted.get(list.equals("L1") ? 0 : 1).add(one.id);
        }
    }

    void publish(int k) {
        final StringBuilder b = new StringBuilder("#profile-title: " + IDS[k] + "\n");
        for (String h : docs.get(k)) b.append("tg://proxy?server=").append(h).append("&port=443&secret=").append(settings.get(h).getSecret()).append("#n-").append(h).append('\n');
        SimHttp.serve(URLS[k], b.toString());
    }

    List<SharedConfig.ProxyInfo> some(int most) {
        final List<SharedConfig.ProxyInfo> out = new ArrayList<>(all);
        Collections.shuffle(out, r);
        out.remove(SharedConfig.currentProxy);
        return new ArrayList<>(out.subList(0, Math.min(out.size(), 1 + r.nextInt(most))));
    }

    void actOnLists() {
        final int k = r.nextInt(2);
        final ProxyListsController c = ProxyListsController.getInstance();
        switch (r.nextInt(seed >= 1_500_000 ? 15 : 12)) {
            case 12: case 13: case 14: editOne(); break;
            case 0: case 1: case 2: FileLog.d("== the user updates " + IDS[k] + ": " + c.updateList(IDS[k], true)); break;
            case 3: case 4: {
                final List<String> doc = docs.get(k);
                for (int i = r.nextInt(1 + doc.size() / 3); i > 0; i--) doc.remove(r.nextInt(doc.size()));
                for (int i = 1 + r.nextInt(5); i > 0; i--) {
                    final String h = pool.get(r.nextInt(pool.size()));
                    if (!doc.contains(h)) doc.add(r.nextInt(doc.size() + 1), h);
                }
                FileLog.d("== the source of " + IDS[k] + " has " + doc.size() + " now: " + doc);
                publish(k);
                break;
            }
            case 5: {
                final int trouble = r.nextInt(4);
                SimHttp.status.remove(URLS[k]);
                SimHttp.slowMs.put(URLS[k], trouble == 0 ? 200L : trouble == 1 ? 1_000L + r.nextInt(50_000) : 500L);
                if (trouble == 2) SimHttp.status.put(URLS[k], 503); else if (trouble == 3) SimHttp.status.put(URLS[k], 404);
                FileLog.d("== the source of " + IDS[k] + ": " + (trouble == 0 ? "quick" : trouble == 1 ? "takes " + SimHttp.slowMs.get(URLS[k]) + " ms" : trouble == 2 ? "503" : "404"));
                break;
            }
            case 6: {
                final List<SharedConfig.ProxyInfo> gone = some(3);
                final List<ProxyListsController.Deleted> d = ProxyListsController.deleteProxies(gone);
                deleted(d, false);
                FileLog.d("== deletes " + gone + " (" + d.size() + ")");
                if (r.nextBoolean()) AndroidUtilities.runOnUIThread(() -> { FileLog.d("== Undo " + gone); ProxyListsController.undoDeletes(d); deleted(d, true); refresh(); }, 500 + r.nextInt(5_000));
                break;
            }
            case 7: {
                final List<ProxyListsController.Deleted> d = ProxyListsController.removeUnavailable(IDS[k]);
                deleted(d, false);
                FileLog.d("== removes " + d.size() + " unavailable ones from " + IDS[k]);
                if (r.nextBoolean()) AndroidUtilities.runOnUIThread(() -> { FileLog.d("== Undo"); ProxyListsController.undoDeletes(d); deleted(d, true); refresh(); }, 500 + r.nextInt(5_000));
                break;
            }
            case 8: FileLog.d("== restores what was deleted from " + IDS[k]); deleted.get(k).clear(); ProxyListsController.restoreDeleted(IDS[k]); break;
            case 9: {
                final List<SharedConfig.ProxyInfo> its = ProxyListsController.members(IDS[k]);
                if (!SimTest.screenOpen || its.isEmpty()) break;
                FileLog.d("== tab " + IDS[k]);
                final int n = Math.min(8, its.size()), from = r.nextInt(its.size() - n + 1);
                SimTest.tab(IDS[k], its.subList(from, from + n));
                break;
            }
            case 10: {
                final SharedConfig.ProxyInfo p = all.get(r.nextInt(all.size()));
                FileLog.d("== " + (ProxyListsController.isPinned(p) ? "unpins " : "pins ") + p);
                mayBeMine.add(SimTest.id(p));
                ProxyListsController.setPinned(p, !ProxyListsController.isPinned(p));
                break;
            }
            default: {
                final List<SharedConfig.ProxyInfo> mine = some(2);
                FileLog.d("== saves to My Proxies " + mine);
                for (SharedConfig.ProxyInfo p : mine) mayBeMine.add(SimTest.id(p));
                ProxyListsController.saveToMyProxies(mine);
                break;
            }
        }
        refresh();
    }

    /** The proxies there are, after whatever changed them. */
    /** Telegram's form: one of My Proxies gets other settings, new ones or those of a proxy that is there already. */
    void editOne() {
        final String mine = org.telegram.utils.proxy.lists.ListMerger.MY_PROXIES;
        final List<SharedConfig.ProxyInfo> its = new ArrayList<>(ProxyListsController.members(mine));
        its.removeIf(p -> p.settings.getType() != ProxySettings.Type.MTPROTO);
        if (its.isEmpty()) return;
        final SharedConfig.ProxyInfo p = its.get(r.nextInt(its.size()));
        final ProxySettings to = settings.get(pool.get(r.nextInt(pool.size())));
        if (r.nextBoolean()) ProxyListsController.rename(p, "Mine " + r.nextInt(100));
        final String name = ProxyListsController.displayName(p, mine), id = ProxyListsStore.identity(to);
        final boolean pinned = ProxyListsController.isPinned(p), dropped = SimTest.meta(p) != null && SimTest.meta(p).removedFromList;
        final List<java.util.Set<String>> before = new ArrayList<>();
        for (String list : IDS) before.add(ProxyListsStore.membersOf(list));
        FileLog.d("== edits " + p + (p == SharedConfig.currentProxy ? ", in use," : "") + " into " + to.getAddress());
        SimTest.edit(p, to);
        mayBeMine.add(id);
        final SharedConfig.ProxyInfo now = ProxyListsStore.proxiesById().get(id);
        if (now == null || !ProxyListsController.isInMyProxies(now)) wrong.add("edited into " + to.getAddress() + ", it is gone from My Proxies");
        else if (pinned && !ProxyListsController.isPinned(now)) wrong.add("edited into " + to.getAddress() + ", it is not pinned any more");
        else if (name != null && !name.equals(ProxyListsController.displayName(now, mine))) wrong.add("edited into " + to.getAddress() + ", " + name + " is called " + ProxyListsController.displayName(now, mine));
        for (int k = 0; k < 2; k++) if (!dropped && !before.get(k).equals(ProxyListsStore.membersOf(IDS[k]))) wrong.add(IDS[k] + " has changed with an edit");
        refresh();
    }

    void refresh() {
        if (!lists) return;
        all.clear();
        all.addAll(SharedConfig.proxyList);
        SimTest.rows.retainAll(all);
    }

    void judgeLists() throws Exception {
        final ListsState st = ProxyListsStore.get();
        final Map<String, SharedConfig.ProxyInfo> there = new LinkedHashMap<>();
        for (SharedConfig.ProxyInfo p : SharedConfig.proxyList) if (there.put(SimTest.id(p), p) != null) wrong.add(p + " is there twice");
        final java.util.Set<String> somewhere = new java.util.HashSet<>();
        for (ListsState.Membership m : st.memberships) {
            somewhere.add(m.proxyId);
            if (!there.containsKey(m.proxyId)) wrong.add(m.listId + " has " + m.proxyId + ", which is not there");
            if (m.listId.equals(org.telegram.utils.proxy.lists.ListMerger.MY_PROXIES) && !mayBeMine.contains(m.proxyId)) wrong.add(there.get(m.proxyId) + " is in My Proxies, and nobody has put it there");
        }
        for (Map.Entry<String, SharedConfig.ProxyInfo> e : there.entrySet()) if (!somewhere.contains(e.getKey())) wrong.add(e.getValue() + " belongs to no list");
        for (String id : st.proxies.keySet()) if (!there.containsKey(id)) wrong.add("something is still known about " + id);
        if (SharedConfig.currentProxy != null && !SharedConfig.proxyList.contains(SharedConfig.currentProxy)) wrong.add("the proxy in use, " + SharedConfig.currentProxy + ", is not there");
        for (int k = 0; k < 2; k++) {
            final ListsState.ListInfo l = st.list(IDS[k]);
            final List<String> want = new ArrayList<>(), have = new ArrayList<>(), kept = new ArrayList<>();
            for (String h : docs.get(k)) {
                final String id = ProxyListsStore.identity(settings.get(h));
                if (!l.deleted.contains(id) && !want.contains(id)) want.add(id);
            }
            // Where the user has deleted all that the source has, an update brings nothing, and then it changes nothing (ListMerger).
            for (SharedConfig.ProxyInfo p : ProxyListsController.members(IDS[k])) {
                final String id = SimTest.id(p);
                if (want.contains(id)) have.add(id);
                else if (!ProxyListsController.isPinned(p)) kept.add(p.toString());
                if (l.deleted.contains(id)) wrong.add(IDS[k] + " has " + p + ", which the user deleted from it");
            }
            if (!kept.isEmpty() && !want.isEmpty()) wrong.add(IDS[k] + " still has " + kept + ", which its source no longer has");
            if (!have.equals(want)) {
                final List<String> missing = new ArrayList<>(want);
                missing.removeAll(have);
                wrong.add(IDS[k] + (missing.isEmpty() ? " has another order than its source" : " lacks " + missing));
                if (missing.isEmpty()) FileLog.d("== " + IDS[k] + " has   " + have + "\n                 wanted " + want);
            }
            if (!l.deleted.equals(deleted.get(k))) wrong.add(IDS[k] + " keeps out " + l.deleted.size() + ", and the user has deleted " + deleted.get(k).size());
            if (ProxyListsController.getInstance().isUpdating(IDS[k])) wrong.add(IDS[k] + " says Updating");
            if (l.lastError != null && !(docs.get(k).isEmpty() && l.lastError.equals("NOT_A_LIST"))) wrong.add(IDS[k] + " shows an error: " + l.lastError); // a file with no proxy in it is no list
        }
        ProxyListsStore.save();
        final String stored = MessagesController.getGlobalMainSettings().getString(ProxyListsStore.KEY, null);
        final byte[] bytes = android.util.Base64.decode(stored, android.util.Base64.NO_WRAP);
        if (!java.util.Arrays.equals(org.telegram.utils.proxy.lists.StateCodec.encode(org.telegram.utils.proxy.lists.StateCodec.decode(bytes)), org.telegram.utils.proxy.lists.StateCodec.encode(st))) {
            wrong.add("what is stored is not what is shown");
        }
    }

    // ------------------------------------------------------------------------------------------------------ one run

    /** "Auto-test proxies" (R258): every other user has all lists tested, one in four the open one, and one in four none. SIM_AUTO_TEST: all of them the same. */
    private int autoTest;

    void go() throws Exception {
        final String mode = System.getenv("SIM_AUTO_TEST");
        autoTest = mode != null ? Integer.parseInt(mode) : seed % 2 == 0 ? ProxyCheckScheduler.AUTO_TEST_ALL_LISTS : seed % 4 == 1 ? ProxyCheckScheduler.AUTO_TEST_OPEN_LIST : ProxyCheckScheduler.AUTO_TEST_OFF;
        MessagesController.getGlobalMainSettings().edit().putInt("proxy_auto_test", autoTest).apply();
        engine = r.nextInt(5) != 0 || narrow;
        AppGlobalConfig.engine = engine;
        final int n = 4 + r.nextInt(r.nextInt(3) == 0 ? 60 : 20);
        final double share = new double[] {0, 0.1, 0.3, 0.6, 0.9}[r.nextInt(5)];
        final int speed = r.nextInt(3); // quick, ordinary, slow
        for (int i = 0; i < n; i++) {
            final String h = "p" + i;
            final int k = r.nextInt(20);
            final ProxySettings s = k < 2 ? new ProxySettings(ProxySettings.Type.WEB, h, 443, SimTest.SECRET, true)
                    : k < 7 ? new ProxySettings(ProxySettings.Type.MTPROTO, h, 443, "ee" + SimTest.SECRET.substring(2) + "676f6f676c652e636f6d", true)
                    : new ProxySettings(ProxySettings.Type.MTPROTO, h, 443, SimTest.SECRET, true);
            final SharedConfig.ProxyInfo p = new SharedConfig.ProxyInfo(s);
            SharedConfig.proxyList.add(p);
            all.add(p);
            dead.put(h, i > 0 && r.nextDouble() < share);
            silent.put(h, r.nextBoolean());
            latency.put(h, (long) (new int[] {250, 900, 2_600}[speed] * (0.7 + r.nextDouble())));
        }
        if (filter) {
            final int[] shares = {r.nextInt(6), r.nextInt(8)};   // of ten: dead after a question, and silent later
            for (SharedConfig.ProxyInfo p : all) {
                final String h = p.settings.getAddress();
                final int k = r.nextInt(10);
                if (dead.get(h) || p.settings.getType() == ProxySettings.Type.WEB) continue;
                if (k < shares[0]) { once.add(h); dead.put(h, true); silent.put(h, true); ConnectionsManager.carries.put(h, 1 + r.nextInt(2)); }
                else if (k < shares[0] + shares[1]) { later.add(h); ConnectionsManager.carries.put(h, 16 + r.nextInt(6)); }
                else if (r.nextInt(8) == 0) { closing.add(h); ConnectionsManager.closes.put(h, () -> 1_000 + r.nextInt(24_000)); }
            }
            ConnectionsManager.carries.put("the further questions take their time", 1);
        }
        Collections.shuffle(all, r);
        if (lists) {
            for (int i = 0; i < 30; i++) {
                final String h = "n" + i;
                pool.add(h);
                settings.put(h, new ProxySettings(ProxySettings.Type.MTPROTO, h, 443, r.nextInt(3) == 0 ? "ee" + SimTest.SECRET.substring(2) + "676f6f676c652e636f6d" : SimTest.SECRET, true));
                dead.put(h, r.nextDouble() < share);
                silent.put(h, r.nextBoolean());
                latency.put(h, (long) (new int[] {250, 900, 2_600}[speed] * (0.7 + r.nextDouble())));
            }
            for (SharedConfig.ProxyInfo p : all) {
                settings.put(p.settings.getAddress(), p.settings);
                if (p.settings.getType() == ProxySettings.Type.MTPROTO) pool.add(p.settings.getAddress());
            }
        }
        names(new java.util.TreeSet<>(dead.keySet()));
        final Map<SharedConfig.ProxyInfo, long[]> metas = new LinkedHashMap<>();
        for (SharedConfig.ProxyInfo p : all) {
            final int k = r.nextInt(10);
            if (k < 3) continue; // never checked
            final boolean was = k < 9 ? !dead.get(p.settings.getAddress()) : r.nextBoolean();
            final long age = (1 + r.nextInt(60)) * 60_000L;
            metas.put(p, new long[] {age, was ? latency.get(p.settings.getAddress()) : -1});
            p.available = was;
            p.ping = was ? latency.get(p.settings.getAddress()) : 0;
        }
        SimTest.seed(all, metas);
        SimTest.start(all.get(r.nextInt(n)), false);
        ConnectionsManager.nameInUse(SharedConfig.currentProxy.settings);
        SharedConfig.proxyRotationEnabled = r.nextInt(3) != 0;
        SharedConfig.proxyRotationTimeout = r.nextInt(5);
        ProxyListsController.setSwitchToFastest(r.nextInt(4) == 0);
        final ListsState.ListInfo list = ProxyListsStore.get().list("L1");
        list.lastUpdatedAt = SimTest.REAL0 - 60_000;
        list.autoUpdate = lists && r.nextBoolean();
        if (lists) twoLists(list);
        final long busy = 30_000 + r.nextInt(390_000);
        for (int i = narrow ? 0 : r.nextInt(6); i > 0; i--) {
            final long from = 1_000 + r.nextInt((int) busy - 1_000), len = 2_000 + (long) (Math.pow(r.nextDouble(), 2) * 90_000);
            outages.add(new long[] {from, Math.min(busy, from + len), r.nextInt(3) == 0 ? 1 : 0});
        }
        notices = 500 + r.nextInt(9_000);
        ConnectionsManager.network = new ConnectionsManager.Network() {
            long[] last;
            @Override public long delay(ProxySettings s) {
                last = check(s);
                running++;
                begun.addLast(AndroidUtilities.now);
                while (begun.peekFirst() < AndroidUtilities.now - 600_000) begun.removeFirst();
                if (running > most) most = running;
                final long d = last[0];
                AndroidUtilities.runOnUIThread(() -> running--, d);
                if (idleSince >= 0) wrong.add("a check starts though nobody needs one, " + (AndroidUtilities.now - idleSince) / 1000.0 + " s after the last (" + s.getAddress() + ")");
                return d;
            }
            @Override public long result(ProxySettings s) { return last[1]; }
        };
        if (narrow) {
            final double work = new double[] {150, 400, 900, 1_400}[r.nextInt(4)];   // of the whole line, for a plain check
            final SharedLink link = new SharedLink(work, 400 + r.nextInt(1_600));
            for (SharedConfig.ProxyInfo p : all) {
                final String h = p.settings.getAddress();
                if (dead.get(h)) link.dead.add(h);
                if (p.settings.getSecret().startsWith("ee")) link.work.put(h, work * 1.9); // as a fake-TLS one needs more
            }
            ConnectionsManager.link = link;
            lineWas = "== the line: a plain check needs " + Math.round(work) + " ms of it, a fake-TLS one 1.9 times that; fake-TLS: " + link.work.keySet().stream().filter(h -> !dead.get(h)).sorted().collect(java.util.stream.Collectors.toList());
        }
        if (filter) lineWas = "== the filter: dead after a question " + once + ", silent later " + later + ", close by themselves " + closing;
        final SharedConfig.ProxyInfo[] before = {SharedConfig.currentProxy, SharedConfig.currentProxy};
        ConnectionsManager.onSet = () -> tried = AndroidUtilities.now;
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> {
            final String h = before[0].settings.getAddress();
            final long now = AndroidUtilities.now;
            String last = "";
            for (int i = FileLog.lines.size() - 1; i >= 0 && last.isEmpty(); i--) if (FileLog.lines.get(i).contains("witching to")) last = FileLog.lines.get(i);
            if (!dead.get(h) && up(now) && now - upSince(now) >= 15_000 && !last.contains("keeps dropping") && !last.contains("clearly faster") && !closing.contains(h) && !(later.contains(h) && !later.contains(SharedConfig.currentProxy.settings.getAddress()))) {
                if (narrow) thin[2]++;
                else wrong.add(String.format("%.1f s: auto-switch leaves %s, which works (the network has been back for %.1f s): %s", now / 1000.0, h, (now - upSince(now)) / 1000.0, last.trim()));
            }
        }, NotificationCenter.proxyChangedByRotation);
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> {
            before[0] = before[1];
            before[1] = SharedConfig.currentProxy;
            if (before[1] != null) mayBeMine.add(SimTest.id(before[1]));
        }, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> { if (SimTest.screenOpen) ProxyCheckScheduler.getInstance().lookAgain(SimTest.rows); }, NotificationCenter.proxyChecksStarted);
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> { // as ProxyListActivity: its rows are drawn again, and all lists swept
            refresh();
            for (int i = 0; i < checkNow.size(); i++) if (!ProxyListsStore.proxiesById().containsKey(checkNowOf.get(i))) checkNow.get(i)[1] = 1;
            if (SimTest.screenOpen) SimTest.checkProxyList(SharedConfig.proxyList);
        }, NotificationCenter.proxyListsUpdated);
        SimTest.resume();
        final List<Long> acts = new ArrayList<>();
        for (int i = r.nextInt(16); i > 0; i--) acts.add((long) r.nextInt((int) busy));
        Collections.sort(acts);
        FileLog.d("== seed " + seed + ": " + n + " proxies, " + dead.values().stream().filter(d -> d).count() + " dead, " + (engine ? "engine" : "no engine") + ", speed " + speed + ", Auto-switch "
                + (SharedConfig.proxyRotationEnabled ? "on" : "off") + ", tested by itself: " + new String[] {"the open list", "all lists", "nothing"}[autoTest] + ", timeout (" + new int[] {5, 10, 15, 30, 60}[SharedConfig.proxyRotationTimeout] + " s), in use " + SharedConfig.currentProxy + (dead.get(SharedConfig.currentProxy.settings.getAddress()) ? " (dead)" : ""));
        for (ListsState.ListInfo l : ProxyListsStore.get().lists) if (!l.autoSwitch) FileLog.d("== not for auto-switch: " + l.id);
        if (lineWas != null) FileLog.d(lineWas);
        for (long[] o : outages) FileLog.d("== outage " + o[0] / 1000.0 + " to " + o[1] / 1000.0 + (o[2] == 1 ? " (no network)" : ""));
        for (Map.Entry<String, Boolean> e : dead.entrySet()) if (e.getValue()) FileLog.d("== dead " + e.getKey());
        while (AndroidUtilities.now < busy) {
            SimTest.at(AndroidUtilities.now + 250);
            telegram();
            while (!acts.isEmpty() && acts.get(0) <= AndroidUtilities.now) { acts.remove(0); act(); }
        }
        // Quiet: the network stays, and the user looks at the proxy screen.
        calmFrom = AndroidUtilities.now;
        FileLog.d("== calm");
        if (!inFront) { SimTest.resume(); inFront = true; }
        if (lists) {
            for (int k = 0; k < 2; k++) {
                SimHttp.status.remove(URLS[k]);
                SimHttp.slowMs.put(URLS[k], 300L);
            }
            for (int i = 0; i < 4 * 130; i++) { SimTest.at(AndroidUtilities.now + 250); telegram(); }   // whatever still runs has ended
            for (int k = 0; k < 2; k++) if (!ProxyListsController.getInstance().updateList(IDS[k], true)) wrong.add("Update of " + IDS[k] + " is refused");
            for (int i = 0; i < 4 * 5; i++) { SimTest.at(AndroidUtilities.now + 250); telegram(); }
            refresh();
            for (int k = 0; k < 2; k++) ProxyListsStore.get().list(IDS[k]).autoUpdate = false;
        }
        open();
        lookFrom = AndroidUtilities.now;
        final ProxyCheckScheduler sch = ProxyCheckScheduler.getInstance();
        long quiet = 0, rested = -1;
        while (AndroidUtilities.now < calmFrom + 1_500_000 && quiet < 75_000) {
            SimTest.at(AndroidUtilities.now + 250);
            telegram();
            quiet = sch.isIdle() && running == 0 ? quiet + 250 : 0;
            if (rested < 0 && quiet >= 6_000) rested = AndroidUtilities.now - lookFrom - quiet; // later on auto-switch may look again
        }
        restMs = rested < 0 ? AndroidUtilities.now - lookFrom : rested;
        int web = 0, gone = 0;
        for (SharedConfig.ProxyInfo p : all) {
            if (dead.get(p.settings.getAddress())) gone++;
            if (dead.get(p.settings.getAddress()) && p.settings.getType() == ProxySettings.Type.WEB) web++;
        }
        // Two tries for each dead one, eight at once (four without the engine) for the engine's 10 s (5 s), and 30 s one by one for WEB proxies.
        // A name costs what DNS takes, and up to three blocked addresses.
        final long dueMs = (30_000 + 60_000L * web + 2 * (gone - web + 7) / (engine ? 8 : 4) * (engine || named ? 10_000L : 5_000L)) * (named ? 3 : 2) / 2;
        work = n + " proxies, " + gone + " dead, " + web + " of them WEB, " + (engine ? "engine" : "no engine") + ", speed " + speed + "; at rest after " + restMs / 1000 + " s, due after " + dueMs / 1000 + " s";
        restMs = restMs * 100 / dueMs;
        judge(sch, quiet);
        if (lists) judgeLists();
        if (!wrong.isEmpty()) return;
        // And while nobody needs one: the screen closed, connected.
        if (shown == C && !dead.get(SharedConfig.currentProxy.settings.getAddress()) && !later.contains(SharedConfig.currentProxy.settings.getAddress()) && !closing.contains(SharedConfig.currentProxy.settings.getAddress())) {
            SimTest.closeScreen();
            SimTest.at(AndroidUtilities.now + 40_000);
            idleSince = AndroidUtilities.now;
            for (int i = 0; i < 480; i++) { SimTest.at(AndroidUtilities.now + 250); telegram(); }
        }
    }

    /** L1 has the proxies that a list can bring, L2 some of them and some of its own; WEB ones are the user's. */
    void twoLists(ListsState.ListInfo l1) {
        final ListsState st = ProxyListsStore.get();
        final ListsState.ListInfo l2 = new ListsState.ListInfo();
        l2.id = "L2";
        l2.sourceType = "url";
        l2.sourceValue = URLS[1];
        l2.autoUpdate = r.nextBoolean();
        l2.autoSwitch = r.nextInt(4) != 0;
        l2.lastUpdatedAt = SimTest.REAL0 - 30 * 60_000;
        st.lists.add(l2);
        l1.updateIntervalMinutes = 1 + r.nextInt(5);
        l2.updateIntervalMinutes = 1 + r.nextInt(5);
        final List<String> one = new ArrayList<>(), two = new ArrayList<>();
        for (ListsState.Membership m : new ArrayList<>(st.memberships)) {
            final SharedConfig.ProxyInfo p = ProxyListsStore.proxiesById().get(m.proxyId);
            if (p.settings.getType() != ProxySettings.Type.MTPROTO) {
                m.listId = org.telegram.utils.proxy.lists.ListMerger.MY_PROXIES;
                mayBeMine.add(m.proxyId);
            } else one.add(p.settings.getAddress());
        }
        mayBeMine.add(SimTest.id(SharedConfig.currentProxy));
        deleted.add(new java.util.HashSet<>());
        deleted.add(new java.util.HashSet<>());
        for (String h : pool) if (r.nextInt(3) == 0) two.add(h);
        docs.add(one);
        docs.add(two);
        FileLog.d("== L1 has " + one.size() + ", L2 " + two.size());
        publish(0);
        publish(1);
        SimHttp.slowMs.put(URLS[0], 300L);
        SimHttp.slowMs.put(URLS[1], 500L);
        ProxyListsStore.save();
    }

    void judge(ProxyCheckScheduler sch, long quiet) throws Exception {
        // Whom auto-switch may take: not those only in lists with "Use for auto-switch" off.
        final java.util.Set<String> off = ProxyListsController.excludedFromAutoSwitch();
        long work = 0, mayTake = 0, lasting = 0;
        for (SharedConfig.ProxyInfo p : SharedConfig.proxyList) {
            if (dead.get(p.settings.getAddress())) continue;
            work++;
            if (!off.contains(SimTest.id(p))) mayTake++;
            // One that failed less than half an hour ago, before the run, is not asked for a better connection yet (ProxyRotationController.DEAD_MS).
            final ListsState.ProxyMeta m = ProxyListsStore.meta(SimTest.id(p), false);
            final boolean failedBefore = m != null && m.lastCheckAt > 0 && m.lastOkAt != m.lastCheckAt && SimTest.REAL0 + AndroidUtilities.now - m.lastCheckAt < 30 * 60_000L;
            if (!off.contains(SimTest.id(p)) && !later.contains(p.settings.getAddress()) && !closing.contains(p.settings.getAddress()) && !failedBefore) lasting++;
        }
        final boolean inUseDead = dead.get(SharedConfig.currentProxy.settings.getAddress());
        // Telegram's proxy is dead, and nobody can take its place: then the app goes on looking, now and then.
        // With both Auto-switch and the tests of all lists off nobody else is asked, and it looks once a minute whether the one in use is back.
        final boolean helpless = inUseDead && (SharedConfig.proxyRotationEnabled ? mayTake : autoTest == ProxyCheckScheduler.AUTO_TEST_ALL_LISTS ? work : 0) == 0;
        final boolean drops = closing.contains(SharedConfig.currentProxy.settings.getAddress()); // auto-switch goes on looking, now and then
        if (quiet < 75_000 && !helpless && !drops) wrong.add("not at rest " + (AndroidUtilities.now - calmFrom) / 1000 + " s after the last outage: idle " + sch.isIdle() + ", running " + running);
        if (quiet < 75_000 && drops && !helpless && begun.size() > 10 * MOST_IN_VAIN) wrong.add(begun.size() / 10.0 + " checks a minute, though the proxy in use drops whatever they say");
        if (quiet < 75_000 && helpless) {
            hopeless[0]++;
            hopeless[1] = Math.max(hopeless[1], begun.size());
            if (begun.size() > 10 * (filter ? 35 : MOST_IN_VAIN)) wrong.add(begun.size() / 10.0 + " checks a minute, though nobody can help");
        }
        final Field inFront = ProxyCheckScheduler.class.getDeclaredField("queue");
        inFront.setAccessible(true);
        for (SharedConfig.ProxyInfo p : all) {
            final String h = p.settings.getAddress();
            final ListsState.ProxyMeta m = ProxyListsStore.meta(SimTest.id(p), false);
            final String how = " (" + (m == null ? "never checked" : "stored: " + (m.lastOkAt == m.lastCheckAt ? "ok" : "failed " + m.failStreak) + ", " + (SimTest.REAL0 + AndroidUtilities.now - m.lastCheckAt) / 1000 + " s ago") + ")";
            // A result younger than 15 minutes is not asked for again: what was stored before the run may stand.
            final boolean older = m != null && m.lastCheckAt < SimTest.REAL0 && SimTest.REAL0 + openedAt - m.lastCheckAt < CheckQueue.STALE_MS;
            if (p.checking && (helpless || drops) && quiet < 75_000) continue; // it is being asked again
            if (p.checking) wrong.add(h + " says Checking" + how);
            else if (older) continue;
            // The others are as they were last seen, if ever: nobody has asked for them.
            else if (autoTest != ProxyCheckScheduler.AUTO_TEST_ALL_LISTS && !(autoTest == ProxyCheckScheduler.AUTO_TEST_OPEN_LIST && ((CheckQueue) inFront.get(sch)).isInFront(SimTest.id(p)))) continue;
            else if (narrow && !dead.get(h) && m != null && m.lastCheckAt < SimTest.REAL0) continue; // the run has not asked it
            else if (narrow && !dead.get(h)) { thin[0]++; if (!p.available) { thin[1]++; FileLog.d("== called dead: " + h + how); } }
            else if (!dead.get(h) && !p.available) wrong.add(h + " works and says Unavailable" + how);
            else if (dead.get(h) && p.available && m != null && m.lastCheckAt > SimTest.REAL0) wrong.add(h + " is dead and says Available" + how);
        }
        if (SharedConfig.proxyRotationEnabled && mayTake > 0 && inUseDead) {
            wrong.add("Auto-switch is on, " + mayTake + " work, and Telegram is left with a dead one after " + (AndroidUtilities.now - calmFrom) / 1000 + " s");
        }
        // It hears of a drop, and has its timeout after that: up to a minute.
        if (SharedConfig.proxyRotationEnabled && lasting > 0 && later.contains(SharedConfig.currentProxy.settings.getAddress()) && AndroidUtilities.now - calmFrom > 60_000 + 1_000L * ProxyRotationController.ROTATION_TIMEOUTS.get(SharedConfig.proxyRotationTimeout)) {
            wrong.add("Auto-switch is on, the connection lasts through " + lasting + ", and Telegram is left with " + SharedConfig.currentProxy + ", whose breaks off, after " + (AndroidUtilities.now - calmFrom) / 1000 + " s");
        }
        for (SharedConfig.ProxyInfo p : all) {
            final String h = p.settings.getAddress();
            if (filter && !dead.get(h) && !later.contains(h) && !closing.contains(h) && sch.breaksOff(p) && outages.isEmpty()) wrong.add("the connection through " + h + " lasts, and it says Unstable");
            if (filter && later.contains(h) && sch.lasts(p)) wrong.add("the connection through " + h + " breaks off, and it says that it lasts");
        }
        for (int i = 0; i < checkNow.size(); i++) {
            final int[] c = checkNow.get(i);
            if (c[0] > 1 || c[0] == 0 && c[1] == 0) wrong.add("Check Now " + (i + 1) + " of " + checkNow.size() + " had " + c[0] + " answers" + (c[1] == 1 ? ", the screen was closed" : ""));
        }
        final int places = (engine ? 16 + 2 * CheckQueue.MAX_SILENT : 4) * (named ? 4 : 1);   // a check may be at up to four addresses
        if (most > places + 14) wrong.add(most + " checks at once"); // extra: looks for the network (3, and 3 more on another one), for a sign, for the proof, and six long ones for a screen
        if ((helpless || drops) && (quiet < 75_000 || narrow)) return; // it goes on: there are second tries that wait, or checks that run (which nobody counts on the thin line)
        for (String f : new String[] {"pending", "othersAsked", "secondTries", "retries", "tokens", "runningSince", "answerWaiters", "checkNowPending", "oneMoreTry"}) {
            final Field field;
            try {
                field = ProxyCheckScheduler.class.getDeclaredField(f);
            } catch (NoSuchFieldException e) {
                continue; // older code, to compare with
            }
            field.setAccessible(true);
            final Object o = field.get(sch);
            final int size = o instanceof Map ? ((Map<?, ?>) o).size() : ((Collection<?>) o).size();
            if (size > 0) wrong.add("the scheduler still keeps " + size + " of " + f);
        }
    }
}
