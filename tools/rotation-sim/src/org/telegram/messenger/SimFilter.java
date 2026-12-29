package org.telegram.messenger;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.lists.ListsState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Round 22 (REVIEW R250): the filter in Iran as it was measured on 2026-12-28 from inside the country. A connection through most proxies
 * falls silent after 16 to 21 exchanges, through some after one or two, and through a few it lasts. The proxies here have the
 * same shares as the 94 that answered there (33, 55, 6), and their pings say nothing about it.
 */
final class SimFilter {
    private SimFilter() {}

    /** Telegram's own connection: it carries as much as a check's, 2.5 exchanges a second, and is noticed to be dead 5 s after it fell silent. */
    private static Runnable end;
    private static int connections;
    private static long connectedMs, connectedSince = -1;

    /** So long Telegram needs to connect through a proxy that lets it. */
    private static long connectMs = 700;

    private static void connect(SharedConfig.ProxyInfo p, long inMs) {
        if (end != null) AndroidUtilities.cancelRunOnUIThread(end);
        final Integer carries = ConnectionsManager.carries.get(p.settings.getAddress());
        end = () -> {
            if (SharedConfig.currentProxy != p) return;
            if (carries != null && carries < 5) { // the first answer, and nothing after it: the engine gives up after 4 s
                connected(true); SimTest.setState(SimTest.C);
                end = () -> { connected(false); SimTest.setState(SimTest.P); connect(p, 1_000); };
                AndroidUtilities.runOnUIThread(end, 4_300);
                return;
            }
            connected(true); SimTest.setState(SimTest.C);
            final java.util.function.LongSupplier closes = ConnectionsManager.closes.get(p.settings.getAddress());
            if (carries == null && closes == null) return;
            end = () -> { connected(false); SimTest.setState(SimTest.P); connect(p, connectMs); };
            AndroidUtilities.runOnUIThread(end, carries != null ? carries * 400L + 5_000 : closes.getAsLong()); // a closed one is noticed at once
        };
        connections++;
        AndroidUtilities.runOnUIThread(end, inMs);
    }

    private static void connected(boolean yes) {
        if (yes) connectedSince = AndroidUtilities.now;
        else if (connectedSince >= 0) { connectedMs += AndroidUtilities.now - connectedSince; connectedSince = -1; }
    }

    /** @param first the class of the proxy in use: 'o' dead after an exchange or two, 'l' silent later, 's' lasting, 'd' dead, 'c' closes connections by itself */
    private static List<SharedConfig.ProxyInfo> world(int once, int later, int steady, int dead, char first, boolean autoSwitch) {
        return world(once, later, steady, dead, 0, first, autoSwitch);
    }

    /** Telegram's new network engine, as in the app's debug builds, or tgnet's own four connections for all checks. */
    private static boolean engine = true;

    private static List<SharedConfig.ProxyInfo> world(int once, int later, int steady, int dead, int closing, char first, boolean autoSwitch) {
        org.telegram.messenger.AppGlobalConfig.engine = engine;
        final List<SharedConfig.ProxyInfo> all = new ArrayList<>();
        final java.util.Random r = new java.util.Random(22);
        final List<Character> kinds = new ArrayList<>();
        for (int i = 0; i < once; i++) kinds.add('o');
        for (int i = 0; i < later; i++) kinds.add('l');
        for (int i = 0; i < steady; i++) kinds.add('s');
        for (int i = 0; i < dead; i++) kinds.add('d');
        for (int i = 0; i < closing; i++) kinds.add('c');
        java.util.Collections.shuffle(kinds, r);
        final Map<SharedConfig.ProxyInfo, long[]> metas = new HashMap<>();
        SharedConfig.ProxyInfo inUse = null;
        for (int i = 0; i < kinds.size(); i++) {
            final char k = kinds.get(i);
            final SharedConfig.ProxyInfo p = SimTest.proxy(k + "" + i);
            final long ping = 200 + r.nextInt(400);
            all.add(p);
            if (k == 'd') { SimTest.net(k + "" + i, 10_000, -1); metas.put(p, new long[]{20 * 60_000L, -1}); }
            else { SimTest.net(k + "" + i, 3 * ping, ping); metas.put(p, new long[]{20 * 60_000L, ping}); p.available = true; p.ping = ping; }
            if (k == 'o') ConnectionsManager.carries.put(k + "" + i, 1 + r.nextInt(2));
            if (k == 'l') ConnectionsManager.carries.put(k + "" + i, 16 + r.nextInt(6));
            if (k == 'c') ConnectionsManager.closes.put(k + "" + i, () -> 1_000 + r.nextInt(24_000));
            if (k == first && inUse == null) inUse = p;
        }
        SimTest.seed(all, metas);
        SimTest.start(inUse, false);
        SharedConfig.proxyRotationEnabled = autoSwitch;
        ConnectionsManager.onSet = () -> AndroidUtilities.runOnUIThread(() -> { connected(false); SimTest.setState(SimTest.P); connect(SharedConfig.currentProxy, connectMs); });
        ConnectionsManager.state = SimTest.P;
        AndroidUtilities.runOnUIThread(SimFilter::theClockGoes, 250);
        connect(inUse, 700);
        SimTest.setState(SimTest.P);
        return all;
    }

    /** Whether an answer is one of this round's is read off the wall clock, which stands still in the other scenarios. */
    private static void theClockGoes() {
        try { SimTest.ageWallClock(250); } catch (Exception e) { throw new IllegalStateException(e); }
        AndroidUtilities.runOnUIThread(SimFilter::theClockGoes, 250);
    }

    /** They have just been added: nobody has ever been asked. */
    private static void neverAsked(List<SharedConfig.ProxyInfo> all) {
        for (SharedConfig.ProxyInfo p : all) {
            p.available = false; p.ping = 0; p.availableCheckTime = 0;
            final ListsState.ProxyMeta m = ProxyListsStore.meta(SimTest.id(p), true);
            m.lastCheckAt = 0; m.lastOkAt = 0; m.lastGoodLatencyMs = 0;
        }
    }

    /** Runs until the proxy in use is another one, at most 400 s: the second in which the first of the others had answered. */
    private static double untilLeft(List<SharedConfig.ProxyInfo> all, SharedConfig.ProxyInfo first) {
        double answered = -1;
        while (SharedConfig.currentProxy == first && AndroidUtilities.now < 400_000) {
            SimTest.at(AndroidUtilities.now + 500);
            if (answered < 0 && all.stream().anyMatch(p -> p.available)) answered = AndroidUtilities.now / 1000.0;
        }
        return answered;
    }

    private static char kind(SharedConfig.ProxyInfo p) { return p.settings.getAddress().charAt(0); }

    /** Seconds until the proxy in use is of this kind, looked at each half second; -1: never until then. */
    private static double until(char kind, long most) {
        while (AndroidUtilities.now < most) {
            if (kind(SharedConfig.currentProxy) == kind) return AndroidUtilities.now / 1000.0;
            SimTest.at(AndroidUtilities.now + 500);
        }
        return -1;
    }

    static boolean run(String name) {
        switch (name) {
            case "a-filter-that-cuts-the-old-client": case "a-filter-that-cuts": { // the owner's case: 300 proxies, auto-switch on, the one in use falls silent every few seconds: R250
                engine = name.equals("a-filter-that-cuts");
                world(33, 55, 6, 206, 'l', true);
                final double found = until('s', 300_000);
                SimTest.expect(found > 0 && found <= 75, "a proxy whose connection lasts is in use after " + found + " s");
                final int sets = ConnectionsManager.sets, long1 = ConnectionsManager.longChecks.size();
                SimTest.expect(sets <= 2, "switches until then: " + sets);
                connectedMs = 0;
                final long from = AndroidUtilities.now, before = connections;
                SimTest.at(from + 30 * 60_000L);
                connected(false);
                SimTest.expect(ConnectionsManager.sets == sets && connections == before, "for half an hour nothing changes: " + (ConnectionsManager.sets - sets) + " switches, " + (connections - before) + " new connections");
                SimTest.expect(ConnectionsManager.longChecks.size() == long1, "and nobody is asked any more (" + long1 + " long checks before, " + (ConnectionsManager.longChecks.size() - long1) + " since)");
                break;
            }
            case "some-close-by-themselves": { // as R239 found them from outside Iran: they pass every check, and close a connection after a while: R250
                world(33, 45, 6, 206, 10, 'l', true);
                double found = -1;
                for (long quiet = 0, before = -1; AndroidUtilities.now < 1_800_000 && found < 0; ) {
                    SimTest.at(AndroidUtilities.now + 500);
                    if (kind(SharedConfig.currentProxy) == 's') { if (before < 0) before = AndroidUtilities.now; quiet = AndroidUtilities.now - before; } else before = -1;
                    if (quiet >= 60_000) found = before / 1000.0;
                }
                SimTest.expect(found > 0 && found <= 600, "one that lasts is in use for good after " + found + " s, " + ConnectionsManager.sets + " switches");
                break;
            }
            case "a-slow-link-proves-nothing": { // GPRS: 40 of the 64 questions in the 8 s a long check has for them: R250
                final List<SharedConfig.ProxyInfo> all = SimTest.working(8, 5 * 60_000L);
                ConnectionsManager.inTime = 40;
                SharedConfig.proxyRotationEnabled = true;
                SharedConfig.currentProxy = all.get(0);
                SimTest.setState(SimTest.C);
                for (int i = 0; i < 3; i++) { SimTest.state(20_000 + i * 20_000, SimTest.P); SimTest.state(24_000 + i * 20_000, SimTest.C); }
                final int before = ConnectionsManager.checks.size();
                SimTest.at(120_000);
                SimTest.expect(ConnectionsManager.sets == 1, "one that keeps dropping is left for one whose connection did not break off, though not every question had its turn (" + ConnectionsManager.sets + " switches)");
                SimTest.expect(ConnectionsManager.checks.size() - before <= 16, "nobody is asked again and again (" + (ConnectionsManager.checks.size() - before) + " checks)");
                final int then = ConnectionsManager.proofs.size();
                ProxyCheckScheduler.getInstance().onScreenResumed(new Object());
                SimTest.at(420_000);
                SimTest.expect(ConnectionsManager.proofs.size() - then <= 8, "nor on a proxy screen (" + (ConnectionsManager.proofs.size() - then) + " long checks in five minutes)");
                int said = 0;
                for (SharedConfig.ProxyInfo p : all) if (ProxyCheckScheduler.getInstance().lasts(p)) said++;
                SimTest.expect(said == 0, "and of nobody it says that its connection lasts");
                break;
            }
            case "a-check-cut-short-is-no-proof": { // the phone was busy, and an answer came late: five of 64 questions, and no silence: R250, private run p54
                final List<SharedConfig.ProxyInfo> all = world(0, 12, 0, 0, 'l', true);
                final SharedConfig.ProxyInfo first = SharedConfig.currentProxy, better = all.stream().filter(p -> p != first).max((p, q) -> Long.compare(p.ping, q.ping)).get(); // the slowest
                ConnectionsManager.carries.remove(better.settings.getAddress());
                for (SharedConfig.ProxyInfo p : all) if (p != first) ConnectionsManager.cutShort.put(p.settings.getAddress(), 5);
                while (AndroidUtilities.now < 600_000 && ConnectionsManager.sets == 0) SimTest.at(AndroidUtilities.now + 500);
                SimTest.expect(ConnectionsManager.cutShort.size() <= 3, "all but three have been asked in vain (" + ConnectionsManager.cutShort.size() + ")");
                SimTest.expect(SharedConfig.currentProxy == better, "from one whose connections break off after " + ConnectionsManager.carries.get(first.settings.getAddress()) +
                        " answers nobody goes to one that has given five, but asks once more: to the one that lasts, after " + AndroidUtilities.now / 1000 + " s");
                SimTest.at(900_000);
                SimTest.expect(ConnectionsManager.sets == 1, "and that is all (" + ConnectionsManager.sets + " switches)");
                SimTest.expect(ConnectionsManager.longChecks.size() <= 32, "nobody is asked again and again (" + ConnectionsManager.longChecks.size() + " long checks)");
                break;
            }
            case "a-slow-link-behind-the-filter": { // quick when the proxy in use was asked, and since then no check has time for more than twelve answers: R250
                world(0, 5, 1, 0, 'l', true);
                SimTest.at(12_000);
                ConnectionsManager.inTime = 12;
                final double found = until('s', 900_000);
                SimTest.expect(found > 0, "nobody will know who lasts, so it is tried: the one that does is in use after " + found + " s, " + ConnectionsManager.sets + " switches");
                final int then = ConnectionsManager.sets;
                SimTest.at(AndroidUtilities.now + 600_000);
                SimTest.expect(kind(SharedConfig.currentProxy) == 's' && ConnectionsManager.sets == then, "and it stays (" + (ConnectionsManager.sets - then) + " switches since)");
                break;
            }
            case "a-web-proxy-behind-the-filter": { // the only MTProto proxy breaks off; a WEB proxy's check has one question, and asking twice does not make it two: R250
                world(0, 1, 0, 0, 'l', true);
                for (int i = 1; i < 4; i++) {
                    final SharedConfig.ProxyInfo w = new SharedConfig.ProxyInfo(new org.telegram.utils.proxy.ProxySettings(org.telegram.utils.proxy.ProxySettings.Type.WEB, "w" + i, 443, SimTest.SECRET, true));
                    SharedConfig.proxyList.add(w); SimTest.net("w" + i, 2_000, 100 + i);
                }
                final double found = until('w', 300_000);
                final long asked = ConnectionsManager.checks.stream().filter(c -> c.startsWith("w")).count() + ConnectionsManager.proofs.stream().filter(c -> c.startsWith("w")).count();
                SimTest.expect(found > 0 && asked == 1, "a WEB proxy takes over after " + found + " s, and has not been asked twice for that (" + asked + " checks)");
                break;
            }
            case "web-proxies-cannot-be-asked-at-length": { // one question is all their check has: R250
                final List<SharedConfig.ProxyInfo> all = SimTest.working(1, 5 * 60_000L);
                for (int i = 1; i < 4; i++) {
                    final SharedConfig.ProxyInfo w = new SharedConfig.ProxyInfo(new org.telegram.utils.proxy.ProxySettings(org.telegram.utils.proxy.ProxySettings.Type.WEB, "w" + i, 443, SimTest.SECRET, true));
                    all.add(w); SharedConfig.proxyList.add(w); SimTest.net("w" + i, 900, 100 + i);
                }
                SharedConfig.proxyRotationEnabled = true;
                SharedConfig.currentProxy = all.get(0);
                SimTest.setState(SimTest.C);
                for (int i = 0; i < 3; i++) { SimTest.state(20_000 + i * 20_000, SimTest.P); SimTest.state(24_000 + i * 20_000, SimTest.C); }
                final int before = ConnectionsManager.checks.size();
                SimTest.at(150_000);
                SimTest.expect(ConnectionsManager.sets == 1 && SharedConfig.currentProxy.settings.getType() == org.telegram.utils.proxy.ProxySettings.Type.WEB, "one that keeps dropping is left for a WEB proxy that answers (" + ConnectionsManager.sets + " switches)");
                SimTest.expect(ConnectionsManager.checks.size() - before <= 8, "and nobody is asked again and again (" + (ConnectionsManager.checks.size() - before) + " checks)");
                break;
            }
            case "a-proxy-that-only-answers-once": { // green in the list, and dead after two messages: R250
                world(33, 55, 6, 206, 'o', true);
                final double found = until('s', 300_000);
                SimTest.expect(found > 0 && found <= 28, "from there it ends on one that lasts, too: after " + found + " s, " + ConnectionsManager.sets + " switches");
                SimTest.expect(ConnectionsManager.sets <= 3, "in few steps");
                break;
            }
            case "no-connection-lasts": { // Top 100 alone, from inside Iran: 8, 11, 0, and 80 that say nothing: R250
                final List<SharedConfig.ProxyInfo> all = world(8, 11, 0, 80, 'l', true);
                SimTest.at(20 * 60_000L);
                SimTest.expect(kind(SharedConfig.currentProxy) == 'l', "it stays with one that works for a while each time (" + SharedConfig.currentProxy.settings.getAddress() + ")");
                SimTest.expect(ConnectionsManager.sets == 0, "and goes from none to another that is no better: " + ConnectionsManager.sets + " switches");
                SimTest.expect(ConnectionsManager.longChecks.size() <= 200, "in twenty minutes " + ConnectionsManager.longChecks.size() + " long checks of " + all.size() + " proxies");
                break;
            }
            case "one-that-lasts-had-dropped-in-an-outage": { // R250: its drops were the network's; the others break off whenever they are asked
                final List<SharedConfig.ProxyInfo> all = world(0, 6, 1, 0, 's', true);
                final SharedConfig.ProxyInfo good = SharedConfig.currentProxy;
                SimTest.net(good.settings.getAddress(), 1_900, 950);          // and its ping is the highest
                for (int i = 0; i < 3; i++) { SimTest.state(20_000 + i * 20_000, SimTest.P); SimTest.state(23_000 + i * 20_000, SimTest.C); }
                SimTest.at(100_000);
                SimTest.expect(ProxyCheckScheduler.getInstance().isDropping(good), "it has dropped three times in a minute");
                SharedConfig.ProxyInfo other = null;
                for (SharedConfig.ProxyInfo p : all) if (p != good && other == null) other = p;
                SimTest.userSelects(100_000, other);
                SimTest.setState(SimTest.P); connect(other, 700);
                final double back = until('s', 300_000);
                SimTest.expect(back > 0 && back <= 160, "the user takes another one, which breaks off: it is in use again after " + back + " s");
                final int sets = ConnectionsManager.sets;
                SimTest.at(20 * 60_000L);
                SimTest.expect(ConnectionsManager.sets == sets, "and stays");
                break;
            }
            case "still-answering-at-the-deadline": { // R250: its first answer took 5 s on a slow link, and its further questions 8 more
                final List<SharedConfig.ProxyInfo> all = SimTest.working(6, 5 * 60_000L);
                ConnectionsManager.inTime = 40;
                SharedConfig.proxyRotationEnabled = true;
                SimTest.net("p0", 5_000, 5_000);
                SimTest.state(20_000, SimTest.P);
                SimTest.at(48_000);
                SimTest.expect(ConnectionsManager.sets == 0 && all.get(0) == SharedConfig.currentProxy, "13 s are no silence: it is kept (" + ConnectionsManager.sets + " switches)");
                break;
            }
            case "where-nothing-breaks-off-the-ping-counts": { // R250: three are known to last, and a faster one is new
                final List<SharedConfig.ProxyInfo> all = SimTest.working(8, 5 * 60_000L);
                ProxyCheckScheduler.getInstance().onScreenResumed(new Object());
                SimTest.at(90_000);
                final SharedConfig.ProxyInfo n = SimTest.proxy("n0");
                SimTest.net("n0", 600, 60);
                all.add(n); SharedConfig.proxyList.add(n);
                ProxyCheckScheduler.getInstance().requestSweep(SharedConfig.proxyList);
                SimTest.at(95_000);
                int proved = 0;
                for (SharedConfig.ProxyInfo p : all) if (ProxyCheckScheduler.getInstance().lasts(p)) proved++;
                SimTest.expect(proved >= 3 && !ProxyCheckScheduler.getInstance().lasts(n) && SimTest.fastest(all) == n, "the new one is the fastest, though " + proved + " others are known to last and it is not (" + SimTest.fastest(all) + ")");
                final SharedConfig.ProxyInfo[] broken = new SharedConfig.ProxyInfo[proved];
                for (int i = 0; i < proved; i++) {
                    final String h = "k" + i;
                    broken[i] = SimTest.proxy(h);
                    ConnectionsManager.carries.put(h, 20);                      // they break off
                    SimTest.net(h, 500, 50);
                    all.add(broken[i]); SharedConfig.proxyList.add(broken[i]);
                    ProxyCheckScheduler.getInstance().checkNow(broken[i], null);
                    SimTest.at(AndroidUtilities.now + 15_000);
                    if (i == 0) SimTest.expect(ProxyCheckScheduler.getInstance().breaksOff(broken[0]) && SimTest.fastest(all) == n, "if one breaks off, that is its own doing (" + SimTest.fastest(all) + ")");
                }
                SimTest.expect(ProxyCheckScheduler.getInstance().lasts(SimTest.fastest(all)), "once as many are seen to break off here as last, one that is known to last comes first (" + SimTest.fastest(all) + ")");
                break;
            }
            case "a-connection-that-held-ends-the-trouble": { // R250: between two of those that keep dropping 1, 2, 4, 8 minutes, then ten
                SimTest.working(9, 5 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                SimTest.setState(SimTest.C);
                final List<Long> at = new ArrayList<>();
                ConnectionsManager.onSet = () -> { at.add(AndroidUtilities.now); };
                while (at.size() < 4 && AndroidUtilities.now < 40 * 60_000L) { SimTest.state(AndroidUtilities.now + 9_000, SimTest.P); SimTest.state(AndroidUtilities.now + 3_000, SimTest.C); }
                final List<Long> gaps = new ArrayList<>();
                for (int i = 1; i < at.size(); i++) gaps.add((at.get(i) - at.get(i - 1)) / 1_000);
                SimTest.expect(at.size() == 4 && at.get(0) <= 90_000, "everything drops every 12 s: it leaves the first after " + (at.isEmpty() ? -1 : at.get(0) / 1000) + " s");
                SimTest.expect(gaps.size() == 3 && gaps.get(0) >= 60 && gaps.get(0) <= 100 && gaps.get(1) >= 120 && gaps.get(1) <= 160 && gaps.get(2) >= 240 && gaps.get(2) <= 280, "the next ones after so many seconds: " + gaps);
                SimTest.at(AndroidUtilities.now + 5 * 60_000L + 30_000);        // it holds; the next pause would be of eight minutes
                final long from = AndroidUtilities.now;
                while (at.size() < 5 && AndroidUtilities.now < from + 10 * 60_000L) { SimTest.state(AndroidUtilities.now + 9_000, SimTest.P); SimTest.state(AndroidUtilities.now + 3_000, SimTest.C); }
                SimTest.expect(at.size() == 5 && at.get(4) - from <= 90_000, "after five quiet minutes new trouble is new: " + (at.size() < 5 ? -1 : (at.get(4) - from) / 1000) + " s");
                break;
            }
            case "a-dead-list-and-a-second-look": { // R250: the proxy in use and the first eight are blocked: it is asked once more when somebody answers
                final List<SharedConfig.ProxyInfo> all = SimTest.working(20, 5 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                SimTest.blocked(0, 8);
                SimTest.state(20_000, SimTest.P);
                while (SharedConfig.currentProxy == all.get(0) && AndroidUtilities.now < 90_000) SimTest.at(AndroidUtilities.now + 250);
                SimTest.expect(AndroidUtilities.now <= 50_000, "five more seconds of silence are enough: it is left after " + (AndroidUtilities.now - 20_000) / 1000.0 + " s");
                break;
            }
            case "dead-ones-are-not-waited-for": { // R250: the proxy in use has failed, one that breaks off has answered, and six others are silent
                final List<SharedConfig.ProxyInfo> all = SimTest.working(8, 5 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                SimTest.blocked(0, 0); SimTest.blocked(2, 7);
                ConnectionsManager.carries.put("p1", 20);
                SimTest.state(20_000, SimTest.P);
                while (SharedConfig.currentProxy == all.get(0) && AndroidUtilities.now < 90_000) SimTest.at(AndroidUtilities.now + 250);
                SimTest.expect(SharedConfig.currentProxy == all.get(1) && AndroidUtilities.now <= 41_500, "it is taken at once: after " + (AndroidUtilities.now - 20_000) / 1000.0 + " s");
                break;
            }
            case "it-takes-long-to-come-back": { // R250: each round begins while Telegram is still connecting, and no connection lasts
                connectMs = 10_500;
                world(0, 11, 0, 0, 'l', true);
                SimTest.at(5 * 60_000L);
                final int before = ConnectionsManager.checks.size();
                SimTest.expect(before <= 11, "each is asked once, though the next round begins while its answer is fresh: " + before + " checks of eleven proxies in five minutes");
                SimTest.at(25 * 60_000L);
                SimTest.expect(ConnectionsManager.checks.size() - before <= 20, "those known to break off are not asked each time: " + (ConnectionsManager.checks.size() - before) + " checks in twenty minutes");
                break;
            }
            case "the-search-goes-on-while-it-connects": { // R250: from a dead one to the first that works, which takes three seconds to connect and breaks off
                connectMs = 3_000;
                world(8, 11, 1, 80, 'd', true);
                AndroidUtilities.cancelRunOnUIThread(end);
                final double found = until('s', 300_000);
                SimTest.expect(found > 0 && found <= 29.5, "the only one that lasts is in use after " + found + " s, " + ConnectionsManager.sets + " switches");
                break;
            }
            case "a-screens-check-is-no-proof": { // R250: the third one breaks off, and the open screen asks it all the time, five questions each; auto-switch asks two
                final List<SharedConfig.ProxyInfo> all = SimTest.working(4, 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                ConnectionsManager.carries.put("p3", 20);
                SimTest.net("p1", 6_000, 201); SimTest.net("p2", 6_000, 202);
                SimTest.setState(SimTest.C);
                ConnectionsManager.onSet = () -> SimTest.setState(SimTest.C);
                boolean never = true;
                for (long t = 10_000; t < 120_000; t += 500) {
                    SimTest.at(t);
                    if (t % 20_000 == 0 && t <= 60_000) SimTest.setState(SimTest.P);
                    if (t % 20_000 == 3_000) SimTest.setState(SimTest.C);
                    ProxyCheckScheduler.getInstance().request(all.get(3), org.telegram.utils.proxy.lists.CheckQueue.Priority.VISIBLE, true);
                    never &= SharedConfig.currentProxy != all.get(3);
                }
                SimTest.expect(never && ConnectionsManager.sets == 1, "auto-switch takes another one, whose connection it has seen to last (" + SharedConfig.currentProxy + ")");
                break;
            }
            case "all-of-them-die-after-an-answer": { // R250: Telegram is "connected" for four seconds each time, and nobody can help
                world(8, 0, 0, 0, 'o', true);
                SimTest.at(5 * 60_000L);
                final int before = ConnectionsManager.checks.size();
                SimTest.at(25 * 60_000L);
                SimTest.expect(ConnectionsManager.checks.size() - before <= 200, "a flash of a connection does not begin the search anew: " + (ConnectionsManager.checks.size() - before) + " checks in twenty minutes");
                break;
            }
            case "one-that-hangs-up": { // R255: this proxy closes every connection after the second answer; it works, for as long as each one is there
                final List<SharedConfig.ProxyInfo> all = world(0, 0, 3, 1, 1, 's', false);
                SharedConfig.ProxyInfo it = null, dead = null;
                for (SharedConfig.ProxyInfo p : all) {
                    p.available = false; p.ping = 0;
                    if (kind(p) == 'c') it = p; else if (kind(p) == 'd') dead = p;
                }
                ConnectionsManager.carries.put("the further questions take their time", 1);
                ConnectionsManager.closes.put(it.settings.getAddress(), () -> 60L);
                SimTest.at(5_000);
                final ProxyCheckScheduler s = ProxyCheckScheduler.getInstance();
                s.onScreenResumed(new Object());
                s.requestSweep(new ArrayList<>(SharedConfig.proxyList));
                SimTest.at(9_000);
                SimTest.expect(it.available && it.ping > 0, "it is available, with its ping (" + it.available + ", " + it.ping + " ms)");
                SimTest.at(60_000);
                SimTest.expect(it.available && s.breaksOff(it) && s.standing(it) > 0, "and unstable once it has been asked at length: after the others (" + s.standing(it) + ")");
                SimTest.expect(!dead.available, "the dead one is not");
                SimTest.expect(all.stream().filter(p -> s.lasts(p)).count() == 3 && all.stream().allMatch(p -> s.standing(p) >= 0), "that is its own doing: among the others only the ping counts");
                break;
            }
            case "the-lesser-evil": { // R239, R250: the proxy in use dies; of the two others one breaks off, and the slower one has dropped, and holds in its check
                final List<SharedConfig.ProxyInfo> all = SimTest.working(3, 5 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                ConnectionsManager.carries.put("p1", 20);
                ProxyCheckScheduler.getInstance().noteDropping(all.get(2));
                SimTest.blocked(0, 0);
                SimTest.state(20_000, SimTest.P);
                while (SharedConfig.currentProxy == all.get(0) && AndroidUtilities.now < 90_000) SimTest.at(AndroidUtilities.now + 250);
                SimTest.expect(SharedConfig.currentProxy == all.get(2), "the ping is not what counts between them (" + SharedConfig.currentProxy + ")");
                break;
            }
            case "a-dead-one-that-flaps": { // R250, R112: Telegram says "connected" through a silenced proxy, for a moment, again and again; all others break off
                world(0, 5, 0, 1, 'd', false);
                SimTest.at(19_000);
                SharedConfig.proxyRotationEnabled = true;
                for (long t = 20_000; kind(SharedConfig.currentProxy) == 'd' && t < 120_000; t += 3_000) { SimTest.state(t, SimTest.P); SimTest.state(t + 1_500, SimTest.C); }
                SimTest.expect(kind(SharedConfig.currentProxy) == 'l' && AndroidUtilities.now <= 50_000, "one that works for a while is better than a dead one: after " + AndroidUtilities.now / 1000.0 + " s");
                break;
            }
            case "the-one-that-lasts-is-asked-first": { // R250: it is the slowest of forty, and has been seen to last
                final List<SharedConfig.ProxyInfo> all = world(0, 40, 1, 0, 'l', true);
                SharedConfig.ProxyInfo good = null;
                for (SharedConfig.ProxyInfo p : all) if (kind(p) == 's') good = p;
                SimTest.net(good.settings.getAddress(), 2_000, 990);
                ProxyCheckScheduler.getInstance().checkNow(good, null);
                ProxyCheckScheduler.getInstance().checkNow(SharedConfig.currentProxy, null);
                SimTest.at(9_000);
                final int before = ConnectionsManager.longChecks.size();
                final double found = until('s', 200_000);
                SimTest.expect(found > 0 && found <= 25 && ConnectionsManager.longChecks.size() - before <= 15, "it is in use after " + found + " s and " + (ConnectionsManager.longChecks.size() - before) + " long checks");
                break;
            }
            case "their-first-answers-show-it-all": { // R250: the proxy in use is dead, and the others' long checks end only after its own
                final List<SharedConfig.ProxyInfo> all = SimTest.working(6, 5 * 60_000L);
                SharedConfig.proxyRotationEnabled = true;
                ConnectionsManager.carries.put("nobody", 1);              // the further questions take their time
                SimTest.blocked(0, 0);
                for (int i = 1; i < 6; i++) SimTest.net("p" + i, 3_500, 2_000 + i);
                SimTest.state(20_000, SimTest.P);
                while (SharedConfig.currentProxy == all.get(0) && AndroidUtilities.now < 90_000) SimTest.at(AndroidUtilities.now + 250);
                SimTest.expect(AndroidUtilities.now <= 41_500, "they had answered long before it failed: no second look, it is left after " + (AndroidUtilities.now - 20_000) / 1000.0 + " s");
                break;
            }
            case "the-one-just-chosen-has-its-time": { // R200, R250: others are known to last, connections break off here, and the user takes a faster one
                final List<SharedConfig.ProxyInfo> all = world(0, 3, 2, 0, 's', false);
                for (SharedConfig.ProxyInfo p : all) ProxyCheckScheduler.getInstance().checkNow(p, null);
                SimTest.at(20_000);
                final SharedConfig.ProxyInfo n = SimTest.proxy("n0");
                SimTest.net("n0", 60_000, 90);
                n.available = true; n.ping = 90;
                all.add(n); SharedConfig.proxyList.add(n);
                SimTest.userSelects(20_000, n);
                if (end != null) AndroidUtilities.cancelRunOnUIThread(end);
                SimTest.setState(SimTest.P);
                boolean same = true;
                for (long t = 20_250; t < 29_500; t += 250) { SimTest.at(t); same &= SimTest.fastest(all) == n; }
                SimTest.expect(same, "for ten seconds it is still \"Connecting to the fastest\"");
                break;
            }
            case "from-a-dead-one-to-one-that-lasts": { // the first that works takes over at once, and the search goes on: R250
                world(8, 11, 1, 80, 'd', true);
                final SharedConfig.ProxyInfo first = SharedConfig.currentProxy;
                if (end != null) AndroidUtilities.cancelRunOnUIThread(end); // nothing ever connects through it
                while (SharedConfig.currentProxy == first && AndroidUtilities.now < 120_000) SimTest.at(AndroidUtilities.now + 500);
                final double away = AndroidUtilities.now / 1000.0, found = until('s', 300_000);
                SimTest.expect(away <= 40, "it is left after " + away + " s");
                SimTest.expect(found > 0 && found <= 34, "and the only one that lasts is in use after " + found + " s, " + ConnectionsManager.sets + " switches");
                break;
            }
            case "a-dead-one-in-a-new-list": case "a-dead-one-in-a-new-list-the-old-client": { // R276, a real login from inside Iran: the proxy in use had died, nobody had ever been asked, and every connection breaks off
                engine = name.equals("a-dead-one-in-a-new-list");
                final List<SharedConfig.ProxyInfo> all = world(0, 28, 0, 200, 'd', true);
                neverAsked(all);
                final SharedConfig.ProxyInfo first = SharedConfig.currentProxy;
                if (end != null) AndroidUtilities.cancelRunOnUIThread(end); // nothing ever connects through it
                final double answered = untilLeft(all, first), away = AndroidUtilities.now / 1000.0;
                SimTest.expect(answered > 0 && away - answered <= 6.5, "somebody has answered after " + answered + " s, and the dead one is left after " + away + " s, once it has been asked again");
                break;
            }
            case "it-works-again-in-a-new-list": { // R276, the other side: it was down for a while, and answers its second check, which waits for nobody
                final List<SharedConfig.ProxyInfo> all = world(0, 28, 0, 200, 'd', true);
                neverAsked(all);
                final SharedConfig.ProxyInfo first = SharedConfig.currentProxy;
                if (end != null) AndroidUtilities.cancelRunOnUIThread(end);
                AndroidUtilities.runOnUIThread(() -> SimTest.net(first.settings.getAddress(), 900, 300), 20_000);
                AndroidUtilities.runOnUIThread(() -> SimTest.setState(SimTest.C), 45_000); // Telegram itself needs longer to be back
                SimTest.at(120_000);
                SimTest.expect(SharedConfig.currentProxy == first && ConnectionsManager.sets == 0, "it stays in use, " + ConnectionsManager.sets + " switches");
                break;
            }
            case "a-dead-one-whose-check-cannot-begin": case "it-dropped-a-moment-ago": case "it-flashes-while-its-check-waits": { // R276: a dead WEB proxy in use, and the user has another WEB proxy checked, which takes 30 s: they go one at a time
                final List<SharedConfig.ProxyInfo> all = world(0, 28, 0, 200, 'd', true);
                neverAsked(all);
                final SharedConfig.ProxyInfo[] webs = {null, null};
                for (int i = 0; i < 2; i++) {
                    webs[i] = new SharedConfig.ProxyInfo(new org.telegram.utils.proxy.ProxySettings(org.telegram.utils.proxy.ProxySettings.Type.WEB, "w" + i, 443, SimTest.SECRET, true));
                    SharedConfig.proxyList.add(webs[i]);
                    SimTest.net("w" + i, i == 0 ? 10_000 : 30_000, -1);
                }
                if (end != null) AndroidUtilities.cancelRunOnUIThread(end);
                SharedConfig.currentProxy = webs[0];
                AndroidUtilities.runOnUIThread(() -> ProxyCheckScheduler.getInstance().checkNow(webs[1], null), 21_000);
                if (name.equals("it-dropped-a-moment-ago")) { // the one in use had failed in an outage, Telegram is connected through it since, and its connection breaks off just before the time is up, as they do there
                    AndroidUtilities.runOnUIThread(() -> SimTest.setState(SimTest.C), 24_000);
                    AndroidUtilities.runOnUIThread(() -> SimTest.setState(SimTest.P), 31_800);
                    AndroidUtilities.runOnUIThread(() -> SimTest.setState(SimTest.C), 34_500);
                    SimTest.at(60_000);
                    SimTest.expect(all.stream().anyMatch(p -> p.available) && SharedConfig.currentProxy == webs[0] && ConnectionsManager.sets == 0, "it stays in use, " + ConnectionsManager.sets + " switches");
                    break;
                }
                // A silent one with an open port makes Telegram "connected" for a moment, on and on: each of them gives it no new time.
                if (name.equals("it-flashes-while-its-check-waits")) for (int t = 28_000; t < 60_000; t += 4_000) {
                    AndroidUtilities.runOnUIThread(() -> { if (SharedConfig.currentProxy == webs[0]) SimTest.setState(SimTest.C); }, t);
                    AndroidUtilities.runOnUIThread(() -> { if (SharedConfig.currentProxy == webs[0]) SimTest.setState(SimTest.P); }, t + 1_000);
                }
                final double answered = untilLeft(all, webs[0]), away = AndroidUtilities.now / 1000.0;
                SimTest.expect(answered > 0 && answered < 45 && away - answered <= (name.startsWith("it-flashes") ? 11.5 : 6.5), "somebody has answered after " + answered + " s, and it is left after " + away + " s, though its second check has found no place");
                break;
            }
            case "the-network-breaks-a-long-check": { // a proxy that is fine, a drop, and a silence of the network itself in the middle of its check: R250
                final List<SharedConfig.ProxyInfo> all = world(0, 0, 9, 0, 's', true);
                final SharedConfig.ProxyInfo a = SharedConfig.currentProxy;
                ConnectionsManager.carries.put("nobody", 1); // the further questions take their time
                SimTest.state(30_000, SimTest.P);
                SimTest.state(31_000, SimTest.C);
                SimTest.at(199_000);
                SimTest.expect(ConnectionsManager.longChecks.stream().filter(x -> x.equals(a.settings.getAddress())).count() == 1, "a drop half a minute after its connection was seen to last: nobody is asked");
                SimTest.state(200_000, SimTest.P);
                SimTest.state(201_000, SimTest.C);
                SimTest.at(209_000);
                ConnectionsManager.carries.put(a.settings.getAddress(), 12);     // the check at 210 s breaks off
                SimTest.at(212_000);
                ConnectionsManager.carries.remove(a.settings.getAddress());      // and the network is back
                SimTest.at(300_000);
                SimTest.expect(ConnectionsManager.longChecks.stream().filter(x -> x.equals(a.settings.getAddress())).count() == 3, "at 10 s it lasts; at 210 s it breaks off, and is asked again before anything is decided (" + ConnectionsManager.longChecks + ")");
                SimTest.expect(SharedConfig.currentProxy == a, "and kept: " + all.size() + " others would do as well, and none is needed");
                break;
            }
            case "a-screen-finds-those-that-last": { // auto-switch is off (the default): what the proxy screen offers: R250
                final List<SharedConfig.ProxyInfo> all = world(33, 55, 6, 206, 'l', false);
                SimTest.at(5_000);
                ProxyCheckScheduler.getInstance().onScreenResumed(new Object());
                ProxyCheckScheduler.getInstance().requestSweep(new ArrayList<>(SharedConfig.proxyList));
                double found = -1;
                while (found < 0 && AndroidUtilities.now < 400_000) {
                    SimTest.at(AndroidUtilities.now + 500);
                    final SharedConfig.ProxyInfo f = SimTest.fastest(new ArrayList<>(SharedConfig.proxyList));
                    if (f != null && kind(f) == 's' && ProxyCheckScheduler.getInstance().lasts(f)) found = AndroidUtilities.now / 1000.0 - 5;
                }
                SimTest.expect(found > 0 && found <= 12, "\"Connect to the fastest\" leads to one that lasts after " + found + " s");
                SimTest.at(400_000);
                int unavailable = 0, once = 0;
                for (SharedConfig.ProxyInfo p : all) if (kind(p) == 'o') { once++; if (!p.available) unavailable++; }
                SimTest.expect(once == unavailable, "those that answer once and die are Unavailable: " + unavailable + " of " + once);
                int wrong = 0, said = 0;
                for (SharedConfig.ProxyInfo p : all) if (p.available && ProxyCheckScheduler.getInstance().isDropping(p)) { said++; if (kind(p) != 'l') wrong++; }
                SimTest.expect(wrong == 0 && said > 0, "Unstable: " + said + " of those that fall silent later, and no other (" + wrong + ")");
                SimTest.expect(ConnectionsManager.proofs.size() <= 62, "by " + ConnectionsManager.proofs.size() + " long checks that nobody sees");
                break;
            }
            case "a-screen-where-nothing-is-cut": { // everywhere else: three long checks, and that is all for half an hour: R250
                final List<SharedConfig.ProxyInfo> all = world(0, 0, 60, 0, 's', false);
                SimTest.at(5_000);
                final Object screen = new Object();
                ProxyCheckScheduler.getInstance().onScreenResumed(screen);
                ProxyCheckScheduler.getInstance().requestSweep(new ArrayList<>(SharedConfig.proxyList));
                SimTest.at(120_000);
                SimTest.expect(ConnectionsManager.proofs.size() <= 6, all.size() + " proxies that work: " + ConnectionsManager.proofs.size() + " long checks");
                final int before = ConnectionsManager.proofs.size();
                for (int i = 0; i < 5; i++) {
                    ProxyCheckScheduler.getInstance().onScreenPaused(screen); ProxyCheckScheduler.getInstance().onScreenClosed();
                    SimTest.at(AndroidUtilities.now + 120_000);
                    ProxyCheckScheduler.getInstance().onScreenResumed(screen);
                    ProxyCheckScheduler.getInstance().requestSweep(new ArrayList<>(SharedConfig.proxyList));
                    SimTest.at(AndroidUtilities.now + 60_000);
                }
                SimTest.expect(ConnectionsManager.proofs.size() - before <= 3, "five more visits in a quarter of an hour: " + (ConnectionsManager.proofs.size() - before) + " more");
                break;
            }
            case "three-hundred-just-added": { // R252, the owner: "nearly 300 proxies, nine minutes, and no end": two new lists, four of five dead
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = world(33, 55, 6, 206, 'l', false);
                for (SharedConfig.ProxyInfo p : all) { p.available = false; p.ping = 0; ProxyListsStore.meta(SimTest.id(p), true).lastCheckAt = 0; ProxyListsStore.meta(SimTest.id(p), true).lastOkAt = 0; ProxyListsStore.meta(SimTest.id(p), true).failStreak = 0; }
                SimTest.at(5_000);
                final ProxyCheckScheduler s = ProxyCheckScheduler.getInstance();
                s.onScreenResumed(new Object());
                s.requestSweep(new ArrayList<>(SharedConfig.proxyList));
                double answered = -1, over = -1, lasting = -1;
                while (over < 0 && AndroidUtilities.now < 900_000) {
                    SimTest.at(AndroidUtilities.now + 500);
                    final double t = AndroidUtilities.now / 1000.0 - 5;
                    if (answered < 0 && all.stream().filter(p -> kind(p) != 'd' && kind(p) != 'o').allMatch(p -> p.available)) answered = t;
                    if (lasting < 0 && all.stream().anyMatch(s::lasts)) lasting = t;
                    if (s.isIdle()) over = t;
                }
                SimTest.expect(answered > 0 && answered <= 85, "all that work have their ping after " + answered + " s");
                SimTest.expect(lasting > 0 && lasting <= 45, "the first one is known to last after " + lasting + " s");
                SimTest.expect(over > 0 && over <= 195, "and all " + all.size() + " have their verdict, the dead ones after two tries, the second of 10 s (R263): " + over + " s (600 when each held its place for 10 s)");
                SimTest.expect(all.stream().allMatch(p -> p.available == (kind(p) == 'l' || kind(p) == 's')), "which is right for every one");
                break;
            }
            case "a-slow-one-among-quick-ones": { // REVIEW R263, the owner: "however often I check it, it says No answer", and Telegram connects through it
                final List<SharedConfig.ProxyInfo> all = SimTest.working(30, 20 * 60_000L);
                final SharedConfig.ProxyInfo slow = SimTest.proxy("slow");       // its port opens after 7 s, and then it is quick
                SimTest.net("slow", 7_300, 7_300);
                SimTest.screen(all, 10);
                SimTest.at(30_000);
                final long[] said = {0, 0};
                ProxyCheckScheduler.getInstance().checkNow(slow, ms -> { said[0] = ms; said[1] = AndroidUtilities.now; });
                SimTest.at(60_000);
                SimTest.expect(said[0] == 7_300 && slow.available, "all others answer within half a second; Check Now waits for this one: " + said[0] + " ms");
                SimTest.expect(said[1] - 30_000 < 8_000, "at the first try (after " + (said[1] - 30_000) + " ms)");
                final SharedConfig.ProxyInfo other = SimTest.proxy("other");     // and one that the screen itself asks
                SimTest.net("other", 7_300, 7_300);
                SimTest.memberOf("L1", other, 60);
                SimTest.checkProxyList(SharedConfig.proxyList);
                SimTest.at(120_000);
                SimTest.expect(other.available, "and so does the screen, at its second try");
                // What the owner had: an earlier version had stored that it is dead, so it had one try each time, of 5 s.
                final SharedConfig.ProxyInfo old = SimTest.proxy("old");
                SimTest.net("old", 7_300, 7_300);
                org.telegram.utils.proxy.lists.ProxyHealth.applyCheck(ProxyListsStore.meta(SimTest.id(old), true), System.currentTimeMillis(), -1);
                said[0] = 0;
                ProxyCheckScheduler.getInstance().checkNow(old, ms -> said[0] = ms);
                SimTest.at(150_000);
                SimTest.expect(said[0] == 7_300 && old.available, "one that is known to fail has one try, and that is no shorter: " + said[0] + " ms");
                break;
            }
            case "it-answers-and-falls-silent": { // REVIEW R263: Unavailable, for nothing of use gets through; but Check Now does not say "No answer"
                SimTest.working(4, 20 * 60_000L);
                final SharedConfig.ProxyInfo p = SimTest.proxy("once"), q = SimTest.proxy("twice"), dead = SimTest.proxy("dead");
                SimTest.net("once", 300, 300);
                SimTest.net("twice", 100, 100);
                SimTest.net("dead", 10_000, -1);
                ConnectionsManager.carries.put("once", 3);
                ConnectionsManager.carries.put("twice", 3);
                final ProxyCheckScheduler s = ProxyCheckScheduler.getInstance();
                final long[] said = {0, 0, 0};
                s.checkNow(p, ms -> { said[0] = ms; said[1] = s.answeredBriefly(p); });
                SimTest.at(5_000);
                SimTest.expect(said[0] == 0 && p.checking, "three answers, and silence: nothing is said yet");
                ConnectionsManager.carries.remove("once");                       // its connection was cut once, by the network
                SimTest.at(60_000);
                SimTest.expect(said[0] == 300 && said[1] == 0 && p.available, "at the second try it answers all: it is available, and nothing else is said");
                s.checkNow(q, ms -> { said[0] = ms; said[1] = s.answeredBriefly(q); });
                SimTest.at(100_000);
                SimTest.expect(said[0] == -1 && !q.available && said[1] == 100, "one that falls silent both times is Unavailable, and had answered in " + said[1] + " ms");
                s.checkNow(q, ms -> { said[0] = ms; said[1] = s.answeredBriefly(q); });
                SimTest.at(101_000);
                SimTest.net("twice", 10_000, -1);
                SimTest.at(170_000);
                SimTest.expect(s.answeredBriefly(q) == 0, "a minute later nothing is said of that any more");
                s.checkNow(q, ms -> { said[0] = ms; said[1] = s.answeredBriefly(q); });
                SimTest.at(230_000);
                SimTest.expect(said[0] == -1 && said[1] == 0, "now it does not answer at all: no answer (" + said[1] + ")");
                s.checkNow(dead, ms -> { said[0] = ms; said[1] = s.answeredBriefly(dead); });
                SimTest.at(290_000);
                SimTest.expect(said[0] == -1 && said[1] == 0, "nor does a dead one");
                break;
            }
            case "check-now-on-an-unstable-one": { // R250, R263
                final List<SharedConfig.ProxyInfo> all = world(1, 1, 1, 0, 's', false);
                final Map<Character, Long> said = new HashMap<>();
                SimTest.at(5_000);
                for (SharedConfig.ProxyInfo p : all) ProxyCheckScheduler.getInstance().checkNow(p, ms -> said.put(kind(p), ms));
                SimTest.at(60_000);
                final ProxyCheckScheduler s = ProxyCheckScheduler.getInstance();
                for (SharedConfig.ProxyInfo p : all) {
                    if (kind(p) == 'o') SimTest.expect(said.get('o') == -1L && !p.available && s.answeredBriefly(p) > 0, "dead after two messages: Unavailable, though it did answer (R263: " + s.answeredBriefly(p) + " ms)");
                    if (kind(p) == 'l') SimTest.expect(said.get('l') > 0 && p.available && s.isDropping(p) && !s.lasts(p), "it answers in " + said.get('l') + " ms, and is Unstable");
                    if (kind(p) == 's') SimTest.expect(said.get('s') > 0 && p.available && !s.isDropping(p) && s.lasts(p), "it lasts");
                }
                final SharedConfig.ProxyInfo u = SimTest.proxy("u0");             // nobody knows whether this one lasts, and its ping is the highest
                u.available = true; u.ping = 5_000;
                final List<SharedConfig.ProxyInfo> two = new ArrayList<>();
                for (SharedConfig.ProxyInfo p : all) if (kind(p) == 'l') two.add(p);
                two.add(u);
                SimTest.expect(s.fastestOf(two) == u, "\"Connect to the fastest\" takes one that may last before one that does not (" + s.fastestOf(two) + ")");
                break;
            }
            default:
                return false;
        }
        return true;
    }
}
