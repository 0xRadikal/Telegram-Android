package org.telegram.messenger;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.lists.ProxyHealth;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Which proxies are tested by themselves (round 23, REVIEW R258): those of the open list, unless the user chooses all lists or none.
 * The scenarios of the other files are about "All lists" (SimTest.main).
 */
final class SimAuto extends SimTest {

    /** How many of these the app has asked at least once. */
    static int asked(List<SharedConfig.ProxyInfo> infos) {
        final Set<String> hosts = new HashSet<>(ConnectionsManager.checks);
        int n = 0;
        for (SharedConfig.ProxyInfo i : infos) if (hosts.contains(i.settings.getAddress())) n++;
        return n;
    }

    static int checking(List<SharedConfig.ProxyInfo> infos) {
        int n = 0;
        for (SharedConfig.ProxyInfo i : infos) if (i.checking) n++;
        return n;
    }

    static int untested(List<SharedConfig.ProxyInfo> infos) {
        int n = 0;
        for (SharedConfig.ProxyInfo i : infos) if (sch().isUntested(i)) n++;
        return n;
    }

    /** L1 with 100 proxies, L2 with 100, all of them alive; nobody has asked those of L2 yet, and L1's results are old. */
    static List<SharedConfig.ProxyInfo> both(int mode) {
        AppGlobalConfig.engine = true;
        final List<SharedConfig.ProxyInfo> mine = twoLists();
        for (int i = 0; i < 100; i++) net("p" + i, 500, 200 + i);
        for (SharedConfig.ProxyInfo i : mine) {
            i.available = false;
            i.ping = 0;
            ProxyListsStore.get().proxies.remove(id(i));
        }
        sch().setAutoTest(mode);
        return mine;
    }

    static List<SharedConfig.ProxyInfo> first() {
        return new ArrayList<>(ProxyListsController.members("L1"));
    }

    /** False: no such scenario here. */
    static boolean run(String name) throws Exception {
        switch (name) {
            case "auto-test-the-open-list": { // REVIEW R258
                final List<SharedConfig.ProxyInfo> second = both(ProxyCheckScheduler.AUTO_TEST_OPEN_LIST);
                screen(first(), 10);
                at(120_000);
                expect(asked(first()) == 100, "the open list is tested (" + asked(first()) + " of 100)");
                expect(asked(second) == 0 && untested(second) == 100, "the other one is not, and its rows say so (" + asked(second) + " asked, " + untested(second) + " not tested)");
                tab("L2", second.subList(0, 10));
                final int before = ConnectionsManager.checks.size();
                final long[] t = doneAfter(second, 10, 400_000);
                expect(t[0] > 0 && t[0] - 120_000 <= 2_000 && asked(second) == 100, "the user opens it: now it is, the rows on screen first (after " + (t[0] - 120_000) + " ms)");
                expect(ConnectionsManager.checks.size() - before <= 105, "and nobody else (" + (ConnectionsManager.checks.size() - before) + " checks)");
                tab("L1", first().subList(0, 10));
                at(AndroidUtilities.now + 60_000);
                expect(ConnectionsManager.checks.size() - before <= 105, "back in the first tab its results are young: nothing is asked again");
                break;
            }
            case "auto-test-leaving-a-tab": { // REVIEW R258: most of the first list is dead, and takes its time
                final List<SharedConfig.ProxyInfo> second = both(ProxyCheckScheduler.AUTO_TEST_OPEN_LIST);
                blocked(5, 99);
                at(1_000);
                screen(first(), 10);
                at(4_000);
                final int begun = asked(first());
                tab("L2", second.subList(0, 10));
                expect(begun < 60 && checking(first()) <= begun, "what had not started is dropped, and its rows do not say Checking (" + begun + " had, " + checking(first()) + " still say so)");
                at(20_000);
                expect(asked(second) == 100 && asked(first()) == begun, "the open list is tested, and nothing more of the one before (" + asked(second) + "; " + asked(first()) + ")");
                tab("L1", first().subList(0, 10));
                at(300_000);
                expect(asked(first()) == 100, "back there the rest follows at once, in the same half minute (" + asked(first()) + ")");
                expect(sch().isIdle() && checking(first()) == 0 && checking(second) == 0, "and all of it ends");
                break;
            }
            case "auto-test-and-test-all": { // REVIEW R258: the user asked for that: it is not stopped
                final List<SharedConfig.ProxyInfo> second = both(ProxyCheckScheduler.AUTO_TEST_OPEN_LIST);
                screen(first(), 10);
                at(60_000);
                blocked(20, 99);
                final int before = ConnectionsManager.checks.size();
                sch().recheck(first(), first().subList(0, 10));
                at(62_000);
                tab("L2", second.subList(0, 10));
                at(400_000);
                expect(new HashSet<>(ConnectionsManager.checks.subList(before, ConnectionsManager.checks.size())).size() == 200,
                        "Test All goes on to its end behind the other tab ("
                                + new HashSet<>(ConnectionsManager.checks.subList(before, ConnectionsManager.checks.size())).size() + " of 200 asked since)");
                expect(kept("askedByUser") == 0, "and nothing is kept of it (" + kept("askedByUser") + ")");
                break;
            }
            case "auto-test-off": { // REVIEW R258
                final List<SharedConfig.ProxyInfo> second = both(ProxyCheckScheduler.AUTO_TEST_OFF);
                screen(second, 10);
                shownList = "L2";
                checkProxyList(SharedConfig.proxyList);
                at(60_000);
                rowsNow(second.subList(10, 20));                       // the user scrolls
                at(65_000);
                tab("L1", first().subList(0, 10));
                tab("L2", second.subList(0, 10));
                at(120_000);
                expect(ConnectionsManager.checks.isEmpty() && untested(second) == 100 && checking(second) == 0, "nothing is asked: neither the open list nor what comes on screen ("
                        + ConnectionsManager.checks.size() + " checks)");
                final long[] told = {0};
                sch().checkNow(second.get(40), t -> told[0] = t);
                at(125_000);
                expect(told[0] > 0 && ConnectionsManager.checks.size() == 1 && !sch().isUntested(second.get(40)), "but Check Now asks its proxy (" + told[0] + " ms), and that one alone");
                final int before = ConnectionsManager.checks.size();
                sch().recheck(second, second.subList(0, 10));
                at(300_000);
                expect(asked(second) == 100 && asked(first()) == 0 && untested(second) == 0, "and Test All its list (" + asked(second) + "; of the other " + asked(first()) + ")");
                expect(ConnectionsManager.checks.size() - before <= 105, "once (" + (ConnectionsManager.checks.size() - before) + " checks)");
                expect(fastest(second) == second.get(0), "the fastest is known then");
                closeScreen();
                break;
            }
            case "auto-test-off-and-a-dead-proxy-in-use": case "auto-test-the-open-list-and-a-dead-proxy-in-use": { // R258: "Off" is off, also for a look at whether the network works
                final boolean off = name.startsWith("auto-test-off");
                MessagesController.getGlobalMainSettings().edit().putInt("proxy_auto_test", off ? ProxyCheckScheduler.AUTO_TEST_OFF : ProxyCheckScheduler.AUTO_TEST_OPEN_LIST).apply();
                AppGlobalConfig.engine = true;
                final List<SharedConfig.ProxyInfo> all = working(10, 3 * 60_000L); // they worked three minutes ago: nobody has to ask them
                net("p0", 10_000, -1);
                start(all.get(0), false);
                SharedConfig.proxyRotationEnabled = false;
                state(0, P);
                at(20_000);
                screen(all, 8);
                at(25_000);
                sch().checkNow(all.get(0), null);
                at(320_000);
                final long others = ConnectionsManager.checks.stream().filter(h -> !h.equals("p0")).count(), itself = ConnectionsManager.checks.size() - others;
                expect(itself > 0, "the one in use is asked, " + itself + " times in five minutes");
                expect(off ? others == 0 : others > 0 && others <= 8, others + " times one of the others, that is known to work, for a sign of the network");
                break;
            }
            case "auto-test-off-and-auto-switch": { // REVIEW R258: that has a switch of its own
                both(ProxyCheckScheduler.AUTO_TEST_OFF);
                SharedConfig.proxyRotationEnabled = true;
                net("p0", 10_000, -1);
                state(60_000, P);
                final SharedConfig.ProxyInfo inUse = SharedConfig.currentProxy;
                final long found = untilSwitched(inUse, 120_000);
                expect(found > 0 && found <= 20_000, "the proxy in use dies: auto-switch asks the others, and finds one (after " + found + " ms)");
                break;
            }
            case "auto-test-turned-off-in-the-middle": { // REVIEW R258
                final List<SharedConfig.ProxyInfo> second = both(ProxyCheckScheduler.AUTO_TEST_ALL_LISTS);
                blocked(5, 99);
                screen(first(), 10);
                at(3_000);
                final int begun = ConnectionsManager.checks.size();
                sch().setAutoTest(ProxyCheckScheduler.AUTO_TEST_OFF);
                at(3_100);
                expect(checking(second) == 0 && untested(second) == 100, "what had not started is dropped at once, and says so (" + untested(second) + ")");
                at(400_000);
                expect(ConnectionsManager.checks.size() - begun <= 60 && asked(second) == 0 && sch().isIdle(), "what ran ends, with its second tries, and that is all ("
                        + (ConnectionsManager.checks.size() - begun) + " more)");
                sch().setAutoTest(ProxyCheckScheduler.AUTO_TEST_ALL_LISTS);
                checkProxyList(SharedConfig.proxyList);
                at(900_000);
                expect(asked(second) == 100, "turned on again, all lists are tested");
                break;
            }
            case "auto-test-a-dead-open-list": { // REVIEW R258: the proxy in use dies, and so has the whole open list; the other one works
                final List<SharedConfig.ProxyInfo> second = both(ProxyCheckScheduler.AUTO_TEST_OPEN_LIST);
                screen(first(), 10);
                at(60_000);
                blocked(0, 99);
                state(61_000, P);
                at(400_000);
                expect(asked(second) == 0, "nobody in the open list answers: the other one is left alone all the same (" + asked(second) + " asked)");
                expect(first().stream().noneMatch(i -> i.available), "the open list says so");
                tab("L2", second.subList(0, 10));
                at(405_000);
                expect(fastest(second) != null, "opened, the other one offers its fastest within seconds");
                break;
            }
            case "the-connection-is-a-witness": { // REVIEW R264: the proxy lets nobody have a second connection, and Telegram has the first
                final List<SharedConfig.ProxyInfo> all = working(5, 60_000L);
                UserConfig.activated = true;
                net("p0", 10_000, -1);
                final boolean[] alive = {true};
                ConnectionsManager.api = (req, d) -> { if (alive[0]) AndroidUtilities.runOnUIThread(() -> d.run(req, null), 150); };
                state(0, C);
                at(40_000);
                final long[] told = {0};
                sch().checkNow(all.get(0), t -> told[0] = t);
                at(60_000);
                expect(told[0] == 300 && all.get(0).available && all.get(0).ping == 300, "the check fails, and Telegram's own connection answers: " + told[0] + " ms");
                expect(!ProxyHealth.lastCheckFailed(ProxyListsStore.meta(id(all.get(0)), false)), "nothing is stored against it");
                alive[0] = false;                                          // "connected", and dead: nobody has noticed yet
                sch().checkNow(all.get(0), t -> told[0] = t);
                at(120_000);
                expect(told[0] == -1 && !all.get(0).available, "a connection that answers nothing is no witness (" + told[0] + ")");
                sch().checkNow(all.get(2), t -> told[0] = t);
                at(130_000);
                expect(told[0] == 202, "the others are asked as ever (" + told[0] + ")");
                expect(ConnectionsManager.requests.size() <= 4, "it is a question or two (" + ConnectionsManager.requests.size() + ")");
                break;
            }
            case "a-check-without-an-end-and-the-witness": { // R264, without the engine (lab run lab924): the check connects again and again and never gets to ask, while Telegram is connected through that very proxy
                final List<SharedConfig.ProxyInfo> all = working(5, 60_000L, false);
                final SharedConfig.ProxyInfo mine = SimTest.proxy("192.0.2.9"); // an address: the check of a name has an end of its own (ProxyHosts)
                SharedConfig.currentProxy = mine;
                UserConfig.activated = true;
                net("192.0.2.9", -1, -1);
                final boolean[] alive = {true};
                ConnectionsManager.api = (req, d) -> { if (alive[0]) AndroidUtilities.runOnUIThread(() -> d.run(req, null), 150); };
                state(0, C);
                at(40_000);
                final long[] told = {0};
                sch().checkNow(mine, t -> told[0] = t);
                at(59_000);
                expect(told[0] == 0 && sch().isPending(mine), "it is given its time (" + told[0] + ")");
                at(61_000);
                expect(told[0] == 300 && mine.available && mine.ping == 300 && !sch().isPending(mine), "then Telegram's own connection has answered for it: " + told[0] + " ms");
                alive[0] = false;
                sch().checkNow(mine, t -> told[0] = t);
                at(120_000);
                expect(told[0] == 300 && sch().isPending(mine), "a connection that answers nothing is no witness (" + told[0] + ")");
                at(125_000);
                expect(told[0] == -1 && !sch().isPending(mine), "and after a minute it is over (" + told[0] + ")");
                sch().checkNow(all.get(2), t -> told[0] = t);
                at(130_000);
                expect(told[0] == 202, "the others are asked as ever (" + told[0] + ")");
                break;
            }
            case "the-row-follows-the-connection": { // REVIEW R264, the owner: "Unavailable, and it connects, and works well"
                final List<SharedConfig.ProxyInfo> all = working(5, 60_000L);
                UserConfig.activated = true;
                net("p3", 10_000, -1);
                screen(all, 5);
                sch().checkNow(all.get(3), null);
                at(60_000);
                expect(!all.get(3).available, "its checks fail");
                closeScreen();                                             // and nobody checks it any more
                ConnectionsManager.api = (req, d) -> AndroidUtilities.runOnUIThread(() -> d.run(req, null), 120);
                userSelects(61_000, all.get(3));
                state(61_100, P);
                state(62_000, C);
                at(80_000);
                expect(!all.get(3).available, "connected for a few seconds: that proves little");
                at(95_000);
                expect(all.get(3).available && all.get(3).ping == 240, "for half a minute, and it answers: the row says so (" + all.get(3).ping + " ms)");
                userSelects(96_000, all.get(1));
                state(96_100, P);
                state(96_500, C);
                at(200_000);
                expect(all.get(3).available, "and still does when Telegram has gone to another one");
                break;
            }
            default:
                return false;
        }
        return true;
    }
}
