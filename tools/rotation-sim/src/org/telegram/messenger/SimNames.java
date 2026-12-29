package org.telegram.messenger;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxyHosts;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.ProxyHealth;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Proxies that have a name (round 21, SPEC §5.6): what home and mobile networks in Iran do to them, measured on 2026-12-25: DNS that
 * answers with 10.10.34.35, secure DNS that is blocked, and names with several addresses of which one gets through.
 */
final class SimNames extends SimTest {

    static final String A = "198.51.100.1", B = "198.51.100.2", C4 = "198.51.100.3", D = "198.51.100.4", LIE = "10.10.34.35";

    /** The addresses that answer, after ms; all others are silent, as blocked ones are. */
    static void reach(long ms, String... good) {
        final List<String> l = Arrays.asList(good);
        ConnectionsManager.at = new ConnectionsManager.At() {
            public long delay(ProxySettings s, String ip) { return l.contains(ip) ? ms : 10_000; }
            public long result(ProxySettings s, String ip) { return l.contains(ip) ? ms : -1; }
        };
    }

    static int asked(String ip) {
        return Collections.frequency(ConnectionsManager.asked, ip);
    }

    /** One proxy with this name; the engine; nobody uses it. */
    static SharedConfig.ProxyInfo one(String host) {
        AppGlobalConfig.engine = true;
        final SharedConfig.ProxyInfo p = proxy(host);
        seed(Arrays.asList(p), metas());
        SharedConfig.proxyRotationEnabled = false;
        network();
        return p;
    }

    static final long[] told = {0, 0};

    static void checkNow(SharedConfig.ProxyInfo p) {
        told[0] = 0;
        ProxyCheckScheduler.getInstance().checkNow(p, t -> { told[0] = t; told[1] = AndroidUtilities.now; });
    }

    /** False: no such scenario here. */
    static boolean run(String name) throws Exception {
        switch (name) {
            case "one-address-of-four": { // REVIEW R234: TCI, Respina, Pishgaman, Pasargad: 0100
                final SharedConfig.ProxyInfo p = one("four.example.org");
                dns.name("four.example.org", A, B, C4, D);
                reach(300, B);
                checkNow(p);
                at(5_000);
                expect(told[0] == 300 && told[1] < 2_000, "it answers at the second address, " + told[1] + " ms after the tap (one address at a time: never, 12 s each)");
                expect(p.available && p.ping == 300, "Available, with the ping of the address that answered");
                expect(ConnectionsManager.asked.equals(Arrays.asList(A, B)), "the others were not needed " + ConnectionsManager.asked);
                ConnectionsManager.asked.clear();
                checkNow(p);
                at(6_000);
                expect(told[0] == 300 && told[1] < 5_500 && ConnectionsManager.asked.equals(Arrays.asList(B)), "the next check goes to it at once " + ConnectionsManager.asked);
                expect(countLog("checks at once from now on") == 0, "waiting for a blocked address is no sign of a slow link");
                return true;
            }
            case "the-fifth-address": { // REVIEW R234: four are blocked: it is found within the check's time, and the pace does not suffer
                final SharedConfig.ProxyInfo p = one("five.example.org");
                dns.name("five.example.org", A, C4, D, "198.51.100.5", B);
                reach(400, B);
                checkNow(p);
                at(9_000);
                expect(told[0] == 400 && told[1] < 7_000, "found after " + told[1] + " ms");
                expect(countLog("checks at once from now on") == 0, "the answer took 0.4 s, not 6.4: the pace stays");
                return true;
            }
            case "the-sixth-address-on-a-slow-link": { // REVIEW R243: 4 s after each other: the check is over before its turn
                final SharedConfig.ProxyInfo p = one("six.example.org"), q = proxy("slow.example.org");
                dns.name("six.example.org", A, C4, "198.51.100.5", "198.51.100.6", "198.51.100.7", B);
                dns.name("slow.example.org", D);
                ConnectionsManager.at = new ConnectionsManager.At() {
                    public long delay(ProxySettings s, String ip) { return ip.equals(D) ? 7_000 : ip.equals(B) ? 3_000 : 10_000; }
                    public long result(ProxySettings s, String ip) { return ip.equals(D) ? 7_000 : ip.equals(B) ? 3_000 : -1; }
                };
                checkNow(q);
                at(8_000);
                expect(told[0] == 7_000 && countLog("checks at once from now on") == 1, "the link is a slow one");
                ConnectionsManager.asked.clear();
                checkNow(p);
                at(19_000);
                expect(told[0] == 0 && ConnectionsManager.asked.equals(Arrays.asList(A, C4, "198.51.100.5", "198.51.100.6")), "the first try is not the last word " + ConnectionsManager.asked);
                at(40_000);
                expect(told[0] == 3_000 && p.available, "the second one begins with those that had no time yet " + ConnectionsManager.asked);
                expect(ConnectionsManager.asked.subList(4, ConnectionsManager.asked.size()).equals(Arrays.asList("198.51.100.7", B)), "and needs no other " + ConnectionsManager.asked);
                return true;
            }
            case "the-silent-one-is-last": { // REVIEW R234: A was silent while B answered; when B is blocked as well, C comes before A
                final SharedConfig.ProxyInfo p = one("three.example.org");
                dns.name("three.example.org", A, B, C4);
                reach(300, B);
                checkNow(p);
                at(5_000);
                ConnectionsManager.asked.clear();
                reach(300, C4);
                checkNow(p);
                at(10_000);
                expect(told[0] == 300 && ConnectionsManager.asked.equals(Arrays.asList(B, C4)), "A is not needed " + ConnectionsManager.asked);
                return true;
            }
            case "another-network-another-verdict": { // REVIEW R235: mobile data blocks secure DNS, and Wi-Fi does not
                final SharedConfig.ProxyInfo p = one("a.example.org"), q = proxy("b.example.org");
                ApplicationLoader.networkType = 0;
                dns.secureSilent = true;
                dns.secureMs = 3_000;
                reach(300);
                ConnectionsManager.at = null;
                net("a.example.org", 300, 300);
                net("b.example.org", 300, 300);
                checkNow(p);
                at(10_000);
                dns.secureSilent = false;
                ApplicationLoader.networkType = 1;
                dns.secureAsked = 0;
                checkNow(q);
                at(11_000);
                expect(dns.secureAsked == 1, "on Wi-Fi it is asked at once, not after three minutes (" + dns.secureAsked + ")");
                return true;
            }
            case "nobody-looks-in-the-background": { // REVIEW R234: the user is in another app, and the proxy in use is dead
                final SharedConfig.ProxyInfo p = one("dead.example.org");
                dns.name("dead.example.org", A, B);
                reach(300);
                start(p, true);
                ConnectionsManager.setProxySettings(true, p.settings);
                state(0, P);
                ApplicationLoader.mainInterfacePaused = true;
                at(600_000);
                expect(ConnectionsManager.asked.isEmpty(), "ten minutes in the background, and nothing is asked " + ConnectionsManager.asked);
                resume();
                at(610_000);
                expect(asked(A) == 1 && asked(B) == 1, "back in the app: at once " + ConnectionsManager.asked);
                return true;
            }
            case "the-first-answer-counts": { // REVIEW R243: two addresses work, and the second answers when the check is over
                final SharedConfig.ProxyInfo p = one("two.example.org");
                dns.name("two.example.org", A, B);
                reach(2_000, A, B);
                checkNow(p);
                at(20_000);
                expect(told[0] == 2_000 && told[1] < 3_000 && ConnectionsManager.asked.equals(Arrays.asList(A, B)), "both were asked, and the first has answered " + ConnectionsManager.asked);
                expect(ProxyCheckScheduler.getInstance().resultCount(p) == 1, "that is one result, not two");
                return true;
            }
            case "an-answer-before-the-second-try": { // REVIEW R243: the first failure waits 5 s for its second try, and then it is not needed
                final SharedConfig.ProxyInfo p = one("three.example.org"), q = proxy("slow.example.org");
                dns.name("three.example.org", A, C4, B);
                dns.name("slow.example.org", D);
                ConnectionsManager.at = new ConnectionsManager.At() {
                    public long delay(ProxySettings s, String ip) { return ip.equals(D) ? 7_000 : ip.equals(B) ? 3_000 : 10_000; }
                    public long result(ProxySettings s, String ip) { return ip.equals(D) ? 7_000 : ip.equals(B) ? 3_000 : -1; }
                };
                checkNow(q);
                at(8_000);
                ConnectionsManager.asked.clear();
                checkNow(p);
                at(18_700);
                expect(told[0] == 0 && p.checking, "it waits for its second try, and the row says Checking");
                at(19_500);
                expect(told[0] == 3_000 && p.available && !p.checking, "the answer is there: " + told[0]);
                at(60_000);
                expect(ConnectionsManager.asked.equals(Arrays.asList(A, C4, B)), "nobody asks again " + ConnectionsManager.asked);
                return true;
            }
            case "an-answer-after-the-end": { // REVIEW R243: the third address starts after 8 s and needs three; a proxy known to fail has one try
                final SharedConfig.ProxyInfo p = one("three.example.org"), q = proxy("slow.example.org");
                dns.name("three.example.org", A, C4, B);
                dns.name("slow.example.org", D);
                ConnectionsManager.at = new ConnectionsManager.At() {
                    public long delay(ProxySettings s, String ip) { return ip.equals(D) ? 7_000 : ip.equals(B) ? 3_000 : 10_000; }
                    public long result(ProxySettings s, String ip) { return ip.equals(D) ? 7_000 : ip.equals(B) ? 3_000 : -1; }
                };
                ProxyHealth.applyCheck(ProxyListsStore.meta(id(p), true), System.currentTimeMillis() - 3_600_000, -1);
                checkNow(q);
                at(8_000);
                ConnectionsManager.asked.clear();
                checkNow(p);
                at(18_700);
                expect(told[0] == 0 && p.checking, "the check's time is over, and the last one may still answer");
                at(19_500);
                expect(told[0] == 3_000 && p.available && p.ping == 3_000 && !p.checking, "it does, half a second later");
                expect(ProxyListsStore.meta(id(p), false).failStreak == 0, "and what is stored does");
                at(60_000);
                expect(ConnectionsManager.asked.equals(Arrays.asList(A, C4, B)), "nobody asks again " + ConnectionsManager.asked);
                return true;
            }
            case "what-worked-is-asked-first-after-an-outage": { // REVIEW R243: silence all around takes nobody's place
                final SharedConfig.ProxyInfo p = one("two.example.org");
                dns.name("two.example.org", A, B, C4);
                reach(400, B);
                checkNow(p);
                at(8_000);
                expect(told[0] == 400 && ConnectionsManager.asked.equals(Arrays.asList(A, B)), "B works " + ConnectionsManager.asked);
                reach(400);
                checkNow(p);
                at(19_000);
                reach(400, B);
                ConnectionsManager.asked.clear();
                at(40_000);
                expect(told[0] == 400 && ConnectionsManager.asked.equals(Arrays.asList(B)), "after the outage it is the first again " + ConnectionsManager.asked);
                return true;
            }
            case "dns-lies": { // REVIEW R235: the phone's DNS names the filter's own server
                final SharedConfig.ProxyInfo p = one("lie.example.org");
                dns.phone.put("lie.example.org", Arrays.asList(LIE));
                dns.secure.put("lie.example.org", Arrays.asList(A));
                dns.phoneMs = 20;
                dns.secureMs = 250;
                reach(300, A);
                checkNow(p);
                at(5_000);
                expect(told[0] == 300 && told[1] < 2_500, "secure DNS has the right address: " + told[1] + " ms");
                ConnectionsManager.asked.clear();
                at(400_000);
                checkNow(p);
                at(405_000);
                expect(told[0] == 300 && asked(LIE) == 0, "minutes later DNS lies again, and nobody goes there " + ConnectionsManager.asked);
                return true;
            }
            case "the-filter-names-itself": { // REVIEW R262: until secure DNS answers there is nobody to ask, and nobody is
                final SharedConfig.ProxyInfo p = one("filtered.example.org");
                dns.phone.put("filtered.example.org", Arrays.asList(LIE));
                dns.secure.put("filtered.example.org", Arrays.asList(A));
                dns.phoneMs = 20;
                dns.secureMs = 2_000;
                reach(300, A);
                checkNow(p);
                at(6_000);
                expect(told[0] == 300 && told[1] <= 2_500, "it is asked as soon as secure DNS has named it (" + told[1] + " ms)");
                expect(asked(LIE) == 0, "and nobody at the filter's own address (" + asked(LIE) + ")");
                ConnectionsManager.nameInUse(p.settings);
                expect(ConnectionsManager.namedAddress.equals(A), "nor does Telegram go there: " + ConnectionsManager.namedAddress);
                return true;
            }
            case "the-first-address-of-the-one-in-use": { // REVIEW R262: chosen by a link, and nobody has asked for its address yet; it takes 7 s to answer
                final SharedConfig.ProxyInfo p = one("filtered.example.org");
                start(p, false);
                SharedConfig.proxyRotationEnabled = false;
                dns.phone.put("filtered.example.org", Arrays.asList(LIE));
                dns.secure.put("filtered.example.org", Arrays.asList(A, B));
                dns.phoneMs = 20;
                dns.secureMs = 300;
                reach(7_000, A);
                ConnectionsManager.nameInUse(p.settings);
                expect(ConnectionsManager.namedAddress.isEmpty(), "at first nobody knows it");
                state(100, P);
                long t = 0;
                for (long now = 200; now <= 20_000 && t == 0; now += 100) { at(now); if (A.equals(ConnectionsManager.namedAddress)) t = now; }
                expect(t > 0 && t <= 1_000, "Telegram has it as soon as DNS has named it (after " + t + " ms), not when a check of 7 s has ended");
                expect(asked(LIE) == 0, "and never the filter's");
                return true;
            }
            case "one-silence-of-secure-dns": { // REVIEW R262: one question without an answer, among many, and then it answers again
                final SharedConfig.ProxyInfo p = one("a.example.org"), q = proxy("filtered.example.org"), r = proxy("b.example.org");
                dns.phoneMs = 30;
                dns.secureMs = 5_000;
                dns.secureSilent = true;
                net("a.example.org", 300, 300);
                net("b.example.org", 300, 300);
                checkNow(p);
                at(10_000);
                expect(told[0] == 300, "a proxy answers, and secure DNS does not");
                dns.secureSilent = false;
                dns.secureMs = 250;
                dns.secureAsked = 0;
                dns.phone.put("filtered.example.org", Arrays.asList(LIE));
                dns.secure.put("filtered.example.org", Arrays.asList(A));
                reach(300, A, org.telegram.utils.proxy.SimDns.addressOf("a.example.org"), org.telegram.utils.proxy.SimDns.addressOf("b.example.org"));
                at(20_000);
                checkNow(r);
                at(25_000);
                expect(told[0] == 300 && dns.secureAsked == 0, "where the phone's DNS has an address, it is left alone (" + dns.secureAsked + ")");
                at(30_000);
                checkNow(q);
                at(35_000);
                expect(told[0] == 300 && told[1] < 31_500, "where that names the filter itself, it is asked all the same (" + told[0] + ", after " + (told[1] - 30_000) + " ms)");
                return true;
            }
            case "secure-dns-is-blocked": { // REVIEW R235: Rightel, Asiatech: 1.1.1.1 is reset or silent, and the phone's DNS tells the truth
                final SharedConfig.ProxyInfo p = one("a.example.org"), q = proxy("b.example.org"), r = proxy("c.example.org");
                dns.secureSilent = true;
                dns.secureMs = 14_000;
                dns.phoneMs = 30;
                ConnectionsManager.at = null;
                net("a.example.org", 300, 300);
                net("b.example.org", 300, 300);
                net("c.example.org", 300, 300);
                checkNow(p);
                at(2_000);
                expect(told[0] == 300 && told[1] < 500, "nobody waits for it: " + told[1] + " ms");
                at(20_000);
                dns.secureAsked = 0;
                checkNow(q);
                at(25_000);
                expect(told[0] == 300 && dns.secureAsked == 0, "it did not answer while a proxy did: it is blocked here, and left alone (" + dns.secureAsked + ")");
                at(14_000 + 3 * 60_000 + 1_000);
                checkNow(r);
                expect(dns.secureAsked == 1, "after three minutes it has another chance (" + dns.secureAsked + ")");
                return true;
            }
            case "secure-dns-in-an-outage": { // REVIEW R235: no answer from anybody: that is no verdict on secure DNS
                final SharedConfig.ProxyInfo p = one("a.example.org"), q = proxy("b.example.org");
                dns.secureSilent = true;
                dns.phoneSilent = true;
                dns.secureMs = 9_000;
                reach(300);
                checkNow(p);
                at(30_000);
                dns.secureSilent = false;
                dns.phoneSilent = false;
                dns.secureMs = 100;
                // A public address, and the wrong one: of the filter's own the app knows by itself that it needs somebody else (REVIEW R262).
                dns.phone.put("b.example.org", Arrays.asList("203.0.113.66"));
                dns.secure.put("b.example.org", Arrays.asList(B));
                reach(300, B);
                checkNow(q);
                at(35_000);
                expect(told[0] == 300, "the network is back, and secure DNS is asked at once (" + told[0] + ")");
                return true;
            }
            case "asked-in-an-outage": { // REVIEW R241: the question went out while nothing got through, and the next check must not wait for its answer
                final SharedConfig.ProxyInfo p = one("lost.example.org");
                dns.name("lost.example.org", A);
                reach(300, A);
                start(p, true);
                final boolean[] up = {false};
                dns.online = () -> up[0];
                at(1_000);
                checkNow(p);                                // DNS is asked, in vain: the phone's says so after 5 s, secure DNS after 9
                AndroidUtilities.runOnUIThread(() -> up[0] = true, 4_000);
                at(3_900);
                final int before = dns.phoneAsked;
                final long[] second = {0};
                at(5_500);
                expect(told[0] == 0, "nobody has answered yet");
                ProxyHosts.getInstance().check(0, p.settings, false, 5, 0, (time, beganAt) -> second[0] = org.telegram.utils.proxy.lists.CheckAnswer.ping(time));
                at(5_900);
                expect(second[0] == 300 && dns.phoneAsked == before + 1, "the network is back: the new check asks DNS again, and the proxy answers at once (" + second[0] + ")");
                at(7_000);
                expect(told[0] == 300, "and the one from before finds it, too (" + told[0] + ")");
                at(20_000);
                ProxyHosts.getInstance().check(0, p.settings, false, 5, 0, (time, beganAt) -> second[0] = org.telegram.utils.proxy.lists.CheckAnswer.ping(time) + 1);
                at(20_500);
                expect(second[0] == 301 && dns.phoneAsked == before + 1, "its answer is good for a while");
                return true;
            }
            case "dns-was-silent-all-the-time": { // REVIEW R246: nobody has asked the proxy anything; everything else works
                final SharedConfig.ProxyInfo p = one("quiet.example.org"), q = proxy("other.example.org");
                dns.name("other.example.org", D);
                dns.name("quiet.example.org", A);
                reach(300, A, D);
                state(0, C);
                checkNow(q);
                at(1_000);
                ProxyHealth.applyCheck(ProxyListsStore.meta(id(p), true), System.currentTimeMillis() - 3_600_000, -1);  // known to fail: one check
                dns.phoneSilent = dns.secureSilent = true;
                checkNow(p);
                for (int ms : new int[] {9_500, 10_300}) {                                 // another one answers just before the failure, and just after it
                    AndroidUtilities.runOnUIThread(() -> ProxyCheckScheduler.getInstance().checkNow(q, t -> { }), ms);
                }
                at(13_000);
                expect(told[0] == -1 && !p.available && ProxyListsStore.meta(id(p), false).failStreak == 1, "it says Unavailable, and that is not stored");
                dns.phoneSilent = dns.secureSilent = false;
                at(25_000);
                expect(p.available && p.ping == 300 && ConnectionsManager.asked.indexOf(A) >= 0, "DNS is back, and so is the proxy");
                return true;
            }
            case "dns-is-silent-for-ever": { // REVIEW R246: it ends all the same
                final SharedConfig.ProxyInfo p = one("quiet.example.org"), q = proxy("other.example.org");
                dns.name("other.example.org", D);
                reach(300, D);
                state(0, C);
                checkNow(q);
                at(1_000);
                dns.phone.put("quiet.example.org", null);
                dns.secure.put("quiet.example.org", null);
                checkNow(p);
                at(120_000);
                expect(!p.available && !p.checking && ProxyListsStore.meta(id(p), false).failStreak == 1, "stored after all");
                expect(countLog("does not answer, 0 addresses asked") == 3, "after three checks: the first, the second try, and one more (" + countLog("does not answer, 0 addresses asked") + ")");
                return true;
            }
            case "a-name-that-does-not-exist": { // REVIEW R241, R246: "there is no such name" is a verdict, and a silent DNS is none
                final SharedConfig.ProxyInfo p = one("gone.example.org"), q = proxy("silent.example.org");
                dns.phone.put("gone.example.org", new ArrayList<>());
                dns.secure.put("gone.example.org", new ArrayList<>());
                dns.phoneMs = dns.secureMs = 200;
                start(p, true);
                at(1_000);
                final long[] took = {0, 0};
                ProxyHosts.getInstance().check(0, p.settings, false, 5, 0, (time, beganAt) -> { if (time < 0) took[0] = AndroidUtilities.now - 1_000; });
                at(3_000);
                expect(took[0] >= 200 && took[0] < 400, "it does not exist: at once (" + took[0] + ")");
                dns.phone.put("silent.example.org", new ArrayList<>());
                dns.secureSilent = true;
                ProxyHosts.getInstance().check(0, q.settings, false, 5, 0, (time, beganAt) -> { if (time < 0) took[1] = AndroidUtilities.now - 3_000; });
                at(20_000);
                expect(took[1] >= 10_000 && took[1] < 11_000, "nobody knows: after a check's whole time (" + took[1] + ")");
                dns.secureSilent = false;
                state(21_000, C);
                ProxyHealth.applyCheck(ProxyListsStore.meta(id(p), true), System.currentTimeMillis() - 3_600_000, -1);  // known to fail
                checkNow(p);
                at(60_000);
                expect(countLog("check " + Integer.toHexString(id(p).hashCode()) + " started") == 1 && ProxyListsStore.meta(id(p), false).failStreak == 2, "and the screen does not ask for it again");
                return true;
            }
            case "one-check-is-enough": { // REVIEW R241: the screen, or auto-switch, asks the proxy in use: what it finds is good for tgnet, too
                final SharedConfig.ProxyInfo p = one("shared.example.org");
                dns.name("shared.example.org", A, B);
                reach(300, B);
                start(p, true);
                ConnectionsManager.setProxySettings(true, p.settings);
                state(10, P);
                checkNow(p);                                // as the row on the screen does when the user has chosen it
                at(2_500);
                expect(told[0] == 300 && B.equals(ConnectionsManager.namedAddress), "tgnet goes where that check was answered (" + ConnectionsManager.namedAddress + ")");
                expect(asked(A) == 1 && asked(B) == 1, "and nobody asks a second time (" + asked(A) + ", " + asked(B) + ")");
                at(60_000);
                expect(asked(A) + asked(B) <= 6, "later on it looks now and then, as long as there is no connection (" + (asked(A) + asked(B)) + ")");
                reach(3_000, B);
                resume();                                   // it looks again 4 s after that
                final int before = asked(B);
                AndroidUtilities.runOnUIThread(() -> checkNow(p), 3_000);
                at(65_500);
                expect(asked(B) == before + 1, "not while the row is asking it (" + (asked(B) - before) + ")");
                return true;
            }
            case "found-before-the-state-changes": { // REVIEW R241: "connected" is still the last proxy's, and the row's check has found the address
                final SharedConfig.ProxyInfo p = one("quick.example.org");
                dns.name("quick.example.org", A, B);
                reach(300, B);
                start(p, true);
                state(0, C);
                at(1_000);
                ConnectionsManager.setProxySettings(true, p.settings);
                checkNow(p);
                state(4_000, P);                            // tgnet says so 3 s later
                expect(B.equals(ConnectionsManager.namedAddress), "tgnet has it already (" + ConnectionsManager.namedAddress + ")");
                state(4_300, C);
                at(60_000);
                reach(300, A);                              // connected at B, and a check is answered at A: no reason to leave
                checkNow(p);
                at(70_000);
                expect(told[0] == 300 && B.equals(ConnectionsManager.namedAddress), "a connection that holds is left alone (" + ConnectionsManager.namedAddress + ")");
                return true;
            }
            case "lost-with-the-outage": { // REVIEW R241: DNS was asked half a second before the network came back
                final SharedConfig.ProxyInfo p = one("late.example.org");
                dns.name("late.example.org", A);
                reach(300, A);
                start(p, true);
                final boolean[] up = {false};
                dns.online = () -> up[0];
                at(1_000);
                checkNow(p);
                AndroidUtilities.runOnUIThread(() -> up[0] = true, 500);
                at(12_000);
                expect(told[0] == 300, "it is asked again, and the proxy is not dead (" + told[0] + ")");
                return true;
            }
            case "its-address-answers-late-and-goes-on": { // REVIEW R250: the first answer after 9 s, on a slow link, and 8 s of further questions
                final SharedConfig.ProxyInfo p = one("slow.example.org");
                dns.name("slow.example.org", D);
                reach(9_000, D);
                ConnectionsManager.inTime = 40;
                checkNow(p);
                at(40_000);
                expect(told[0] == 9_000 && p.available, "it is waited for (" + told[0] + " ms, told after " + told[1] / 1000.0 + " s)");
                return true;
            }
            case "it-drops-every-fifteen-seconds": { // REVIEW R250: behind a filter that cuts connections; each time it takes 5 s to come back
                final SharedConfig.ProxyInfo p = one("cut.example.org");
                dns.name("cut.example.org", A, B);
                reach(2_000, A);
                start(p, false);
                SharedConfig.proxyRotationEnabled = false;
                ConnectionsManager.setProxySettings(true, p.settings);
                state(100, P);
                state(5_000, C);                            // at the address that was found; it holds for a while
                at(60_000);
                final int before = ConnectionsManager.asked.size();
                for (int i = 0; i < 40; i++) {
                    state(60_000 + i * 15_000L, P);
                    state(65_000 + i * 15_000L, C);
                }
                expect(ConnectionsManager.asked.size() - before <= 4, "its address is not looked for each time (" + (ConnectionsManager.asked.size() - before) + " looks in 40 drops)");
                return true;
            }
            case "a-dead-proxy-in-use": { // REVIEW R241: its addresses are looked for again and again, but ever more seldom; a new network is a new beginning
                final SharedConfig.ProxyInfo p = one("dead.example.org");
                dns.name("dead.example.org", A, B);
                reach(300);                                 // nobody
                start(p, false);
                SharedConfig.proxyRotationEnabled = false;
                ConnectionsManager.setProxySettings(true, p.settings);
                state(100, P);
                at(120_000);
                final int two = asked(A);
                at(1_800_000);
                final int thirty = asked(A);
                expect(two >= 4 && two <= 6, "in the first two minutes: " + two);
                expect(thirty - two >= 10 && thirty - two <= 16, "in the 28 minutes after them: " + (thirty - two));
                ApplicationLoader.online = false;
                state(1_800_100, ConnectionsManager.ConnectionStateWaitingForNetwork);
                at(1_800_150);
                ApplicationLoader.online = true;
                state(1_800_200, P);
                at(1_860_000);
                int before = asked(A);
                expect(before - thirty >= 3, "the network was away: from the beginning (" + (before - thirty) + ")");
                at(2_400_000);
                before = asked(A);
                for (int i = 0; i < 20; i++) {              // it flashes: connected for 2 s, again and again
                    state(2_400_000 + i * 15_000L, C);
                    state(2_402_000 + i * 15_000L, P);
                }
                at(2_700_000);
                expect(asked(A) - before <= 3, "a connection that does not hold is no reason to look each time (" + (asked(A) - before) + ")");
                before = asked(A);
                state(2_700_000, C);
                state(2_740_000, P);                        // this one held
                at(2_745_000);
                expect(asked(A) == before + 1, "one that held is lost: a look after 4 s (" + (asked(A) - before) + ")");
                at(3_600_000);
                before = asked(A);
                ProxyHosts.getInstance().onAppResumed();
                at(3_605_000);
                expect(asked(A) == before + 1, "the user is back in the app (" + (asked(A) - before) + ")");
                return true;
            }
            case "no-dns-at-all": { // REVIEW R234: the owner: "at times even many DNS servers are blocked"
                final SharedConfig.ProxyInfo p = one("known.example.org"), n = proxy("new.example.org");
                final android.content.SharedPreferences saved = ApplicationLoader.applicationContext.getSharedPreferences("proxy_hosts", 0);
                saved.edit().putString("worked", "known.example.org " + A + " 9 " + (System.currentTimeMillis() - 3 * 24 * 3_600_000L) + "\n").apply();
                dns.phoneSilent = true;
                dns.secureSilent = true;
                dns.secureMs = 9_000;
                reach(300, A, B);
                checkNow(p);
                at(3_000);
                expect(told[0] == 300 && told[1] < 500, "it answers where it did three days ago (" + told[0] + ", " + told[1] + " ms)");
                checkNow(n);
                at(60_000);
                expect(told[0] == -1, "one that nobody has ever named does not (" + told[0] + ")");
                return true;
            }
            case "every-address-is-dead": { // REVIEW R234
                final SharedConfig.ProxyInfo p = one("dead.example.org"), q = proxy("refused.example.org");
                dns.name("dead.example.org", A, B, C4);
                dns.name("refused.example.org", D, "198.51.100.5");
                final long[] at = {0, 0};
                ConnectionsManager.at = new ConnectionsManager.At() {
                    public long delay(ProxySettings s, String ip) { return s.getAddress().startsWith("dead") ? 10_000 : 400; }
                    public long result(ProxySettings s, String ip) { return -1; }
                };
                ProxyHosts.getInstance().check(0, p.settings, false, 5, 0, (t, b) -> { at[0] = t; at[1] = AndroidUtilities.now; });
                at(20_000);
                expect(at[0] == -1 && at[1] >= 10_000 && at[1] <= 10_700, "three silent ones: the check ends after its own time, not three times as late (" + at[1] + " ms)");
                expect(ConnectionsManager.asked.equals(Arrays.asList(A, B, C4)), "all have been asked " + ConnectionsManager.asked);
                at[0] = 0;
                ProxyHosts.getInstance().check(0, q.settings, false, 5, 0, (t, b) -> { at[0] = t; at[1] = AndroidUtilities.now; });
                at(30_000);
                expect(at[0] == -1 && at[1] - 20_000 < 1_000, "both refuse: nobody waits any longer (" + (at[1] - 20_000) + " ms)");
                return true;
            }
            case "another-address-for-the-one-in-use": { // REVIEW R234: its address has been blocked: tgnet's engine stays with it for ever
                final SharedConfig.ProxyInfo p = one("moves.example.org");
                dns.name("moves.example.org", A, B);
                reach(300, A);
                start(p, false);
                SharedConfig.proxyRotationEnabled = false;
                ConnectionsManager.setProxySettings(true, p.settings);
                state(100, P);
                at(1_500);
                expect(ConnectionsManager.namedHost.equals("moves.example.org") && ConnectionsManager.namedAddress.equals(A), "the engine gets the address that answers (" + ConnectionsManager.namedAddress + ")");
                state(1_600, C);
                at(60_000);
                reach(300, B);
                state(60_000, P);
                at(63_900);
                expect(ConnectionsManager.namedAddress.equals(A), "it may be only a moment");
                at(66_500);
                expect(ConnectionsManager.namedAddress.equals(B), "after 4 s another address is looked for, and found (" + ConnectionsManager.namedAddress + ")");
                state(66_600, C);
                final int before = ConnectionsManager.asked.size();
                at(200_000);
                expect(ConnectionsManager.asked.size() == before, "connected: nothing more is asked");
                return true;
            }
            case "chosen-while-another-is-connected": { // REVIEW R234: "connected" is still the last proxy's when a new one is chosen
                final SharedConfig.ProxyInfo p = one("old.example.org"), q = proxy("new.example.org");
                dns.name("old.example.org", D);
                dns.name("new.example.org", A, B);
                reach(300, D, B);
                start(p, false);
                SharedConfig.proxyRotationEnabled = false;
                ConnectionsManager.setProxySettings(true, p.settings);
                state(100, C);
                checkNow(q);                        // it is known now, and B is its address that works
                at(5_000);
                final List<String> known = Arrays.asList(A, B);
                SharedConfig.currentProxy = q;
                ConnectionsManager.setProxySettings(true, q.settings);
                expect(ConnectionsManager.namedAddress.equals(B), "the engine gets the address that has answered (" + ConnectionsManager.namedAddress + ")");
                at(5_050);
                state(5_100, P);
                at(5_200);
                reach(300, A);                      // the network has changed its mind meanwhile
                at(12_000);
                expect(ConnectionsManager.namedAddress.equals(A) && known.contains(A), "and another one when that is silent (" + ConnectionsManager.namedAddress + ")");
                return true;
            }
            case "the-connection-of-the-last-one": { // REVIEW R234: for a moment it is still up, and that proves no address of the new one
                final SharedConfig.ProxyInfo p = one("old.example.org"), q = proxy("new.example.org");
                dns.name("old.example.org", D);
                dns.name("new.example.org", A, B);
                reach(300, D);
                start(p, false);
                SharedConfig.proxyRotationEnabled = false;
                ConnectionsManager.setProxySettings(true, p.settings);
                state(100, C);
                checkNow(q);
                at(40_000);
                expect(told[0] == -1, "its addresses are known, and none has answered");
                SharedConfig.currentProxy = q;
                ConnectionsManager.setProxySettings(true, q.settings);
                expect(A.equals(ConnectionsManager.namedAddress), "tgnet tries the first (" + ConnectionsManager.namedAddress + ")");
                state(40_050, C);
                state(40_100, P);
                reach(300, B);
                at(60_000);
                final String saved = ApplicationLoader.applicationContext.getSharedPreferences("proxy_hosts", 0).getString("worked", "");
                expect(B.equals(ConnectionsManager.namedAddress) && saved.contains(B + " 1 ") && !saved.contains(A + " 1 "), "only the other one has ever worked: " + saved);
                return true;
            }
            case "each-network-has-its-own": { // REVIEW R234, R235: Wi-Fi reaches one address, mobile data another
                final SharedConfig.ProxyInfo p = one("both.example.org");
                dns.name("both.example.org", A, B);
                ApplicationLoader.networkType = 1;
                reach(300, A);
                checkNow(p);
                at(3_000);
                ApplicationLoader.networkType = 0;
                reach(300, B);
                checkNow(p);
                at(6_000);
                ConnectionsManager.asked.clear();
                checkNow(p);
                at(7_000);
                expect(ConnectionsManager.asked.equals(Arrays.asList(B)), "mobile data: B " + ConnectionsManager.asked);
                ApplicationLoader.networkType = 1;
                reach(300, A);
                ConnectionsManager.asked.clear();
                checkNow(p);
                at(8_000);
                expect(ConnectionsManager.asked.equals(Arrays.asList(A)), "Wi-Fi again: A " + ConnectionsManager.asked);
                return true;
            }
            case "the-users-choice-of-dns": { // REVIEW R235
                final SharedConfig.ProxyInfo p = one("choice.example.org"), q = proxy("other.example.org"), r = proxy("third.example.org"), s = proxy("fourth.example.org");
                ConnectionsManager.at = null;
                for (String h : new String[] {"choice", "other", "third", "fourth"}) net(h + ".example.org", 300, 300);
                ProxyHosts.getInstance().setDns(ProxyHosts.DNS_NETWORK, null);
                checkNow(p);
                at(1_000);
                expect(told[0] == 300 && dns.phoneAsked == 1 && dns.secureAsked == 0, "the network's DNS: nobody else is asked");
                ProxyHosts.getInstance().setDns(ProxyHosts.DNS_CLOUDFLARE, null);
                checkNow(q);
                at(2_000);
                expect(told[0] == 300 && dns.phoneAsked == 1 && dns.secureAsked == 1 && dns.servers.get(0)[0].equals("https://162.159.36.1/dns-query"), "Cloudflare: the network's DNS does not hear of it");
                ProxyHosts.getInstance().setDns(ProxyHosts.DNS_CUSTOM, "https://dns.example.net/dns-query");
                checkNow(r);
                at(3_000);
                expect(dns.servers.get(1).length == 1 && dns.servers.get(1)[0].equals("https://dns.example.net/dns-query"), "a server of the user's own");
                dns.secureSilent = true;                    // it goes away, while the network works
                dns.secureMs = 1_000;
                checkNow(s);
                at(4_100);
                checkNow(r);                                // known: answers
                at(5_000);
                checkNow(s);
                at(20_000);
                expect(told[0] == 300 && dns.phoneAsked == 2, "it is blocked: better the network's DNS than none (" + told[0] + ", " + dns.phoneAsked + ")");
                expect("https://a.example/dns-query".equals(ProxyHosts.serverFrom("a.example")) && "https://a.example/x".equals(ProxyHosts.serverFrom(" https://a.example/x ")), "what the user types");
                expect("https://a.example:8443/dns-query".equals(ProxyHosts.serverFrom("a.example:8443/")), "with a port");
                for (String bad : new String[] {null, "", "http://a.example/", "a b", "https://", "https://u@a.example/", "https://a.example/?x=1", "ftp://a"}) expect(ProxyHosts.serverFrom(bad) == null, "no server: " + bad);
                return true;
            }
            case "tgnets-own-connection-asks": { // REVIEW R234: without the engine: Java names an address at each attempt
                final SharedConfig.ProxyInfo p = one("legacy.example.org");
                AppGlobalConfig.engine = false;
                dns.name("legacy.example.org", A, "2001:db8::7", B);
                reach(300);                                 // none answers a check
                start(p, true);
                final String[] got = {null};
                ProxyHosts.getInstance().addressOf("legacy.example.org", ip -> got[0] = ip);
                expect(got[0] == null, "never on the caller's stack");
                at(10);
                expect(A.equals(got[0]), "the first one (" + got[0] + ")");
                ConnectionsManager.setProxySettings(true, p.settings);
                state(100, P);
                final StringBuilder order = new StringBuilder();
                for (int i = 0; i < 4; i++) {
                    ProxyHosts.getInstance().addressOf("legacy.example.org", ip -> order.append(ip.charAt(ip.length() - 1)));
                    at(AndroidUtilities.now + 10);
                }
                expect(order.toString().equals("1212"), "while nothing gets through, one after the other, IPv4 only (" + order + ")");
                state(1_000, C);
                order.setLength(0);
                for (int i = 0; i < 3; i++) {
                    ProxyHosts.getInstance().addressOf("legacy.example.org", ip -> order.append(ip.charAt(ip.length() - 1)));
                    at(AndroidUtilities.now + 10);
                }
                expect(order.toString().equals("111"), "connected: always the same (" + order + ")");
                dns.phone.put("none.example.org", Collections.emptyList());
                dns.secure.put("none.example.org", Collections.emptyList());
                ProxyHosts.getInstance().addressOf("none.example.org", ip -> got[0] = ip);
                at(AndroidUtilities.now + 10);
                expect("".equals(got[0]), "a name without an address: tgnet is told so");
                return true;
            }
            default:
                return false;
        }
    }
}
