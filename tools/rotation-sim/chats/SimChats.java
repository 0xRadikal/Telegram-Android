package org.telegram.messenger;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.utils.network.ChatPages;
import org.telegram.utils.proxy.ProxySettings;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * The list of chats through a proxy where a connection carries only so many bytes (REVIEW R236): the app's own ChatPages and PageSize,
 * against a server that keeps its answers until they are acknowledged and sends them all again, in order, over every new connection, as
 * Telegram's does (and as the lab's test server does; emulator runs 51753643765, 51715287273).
 * <p>
 * The two engines differ in what becomes of an answer that nobody wants any more. tgnet's own connection asks the server to drop it
 * until that says yes. The MTProto engine says so once: over a connection that has fallen silent, that is lost.
 * <p>
 * Wrong is: a page that no connection can carry, chats that never come, a page called late that was on its way.
 */
public final class SimChats implements ConnectionsManager.Session {
    static final int C = ConnectionsManager.ConnectionStateConnected, P = ConnectionsManager.ConnectionStateConnectingToProxy;
    static final int HEAD = 200, CHATS = 400;
    static int row = 480;         // bytes of a chat, packed: 100 of them are 48 KB (ci/mock/api.py); with long last messages twice as much
    static final int SMALL = 900; // config and pinned chats come before the list, some at a time

    /** An answer that the server keeps until it has arrived; bytes of it on the way over the current connection. */
    private static final class Answer { int token, rows, bytes; RequestDelegate d; boolean dropped; }

    final boolean engine;
    final long limit;             // bytes from the server that one connection carries
    final double bytesPerMs;
    final long rttMs, silenceMs;  // so long until a connection that has fallen silent is given up
    final Random r;
    final List<Answer> queue = new ArrayList<>();       // kept by the server
    final List<Answer> toSend = new ArrayList<>();      // requests that have not reached it yet
    final List<Integer> toDrop = new ArrayList<>();
    final List<Integer> asked = new ArrayList<>();
    int connection, tokens, cancelled, tooLarge;
    long carried, busyUntil;
    int smallLeft = 4;
    boolean up, silent;
    int rows;
    long firstAt = -1, allAt = -1;
    long diesAfterMs;             // connections that die by themselves; 0: they do not

    SimChats(boolean engine, long limit, double bytesPerMs, long rttMs, long silenceMs, long seed) {
        this.engine = engine; this.limit = limit; this.bytesPerMs = bytesPerMs; this.rttMs = rttMs; this.silenceMs = silenceMs; this.r = new Random(seed);
    }

    static boolean verbose;

    static void say(String s) { if (verbose) System.out.println(String.format("%8.2f  %s", AndroidUtilities.now / 1000.0, s)); }

    static void state(int s) {
        AndroidUtilities.runOnUIThread(() -> {
            say(s == C ? "connected" : "connecting");
            ConnectionsManager.state = s;
            NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.didUpdateConnectionState);
        });
    }

    // ---- the wire

    void connect() {
        final int id = ++connection;
        carried = 0;
        silent = false;
        busyUntil = AndroidUtilities.now;
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection) return;
            up = true;
            if (smallLeft > 0) smallLeft--;
            if (smallLeft > 0 || id == 1) transmit(id, SMALL, null);
            // The client's first packet: by it the server knows whose connection this is. What it had kept goes out first, also what
            // the packet says is not wanted any more.
            for (Answer a : new ArrayList<>(queue)) transmit(id, a.bytes, a);
            for (int t : new ArrayList<>(toDrop)) {
                toDrop.remove((Integer) t);
                queue.removeIf(a -> a.token == t);
            }
            for (Answer a : new ArrayList<>(toSend)) {
                toSend.remove(a);
                queue.add(a);
                transmit(id, a.bytes, a);
            }
            transmit(id, 60, null);                                      // the answer to its ping
        }, rttMs);
        if (diesAfterMs > 0) AndroidUtilities.runOnUIThread(() -> { if (id == connection) lose(id); }, diesAfterMs / 2 + (long) (r.nextDouble() * diesAfterMs));
    }

    /** The engine says "connecting" for a moment now and then, and has lost nothing (55 of 114 such moments in the lab's logs were under 100 ms). */
    void blips() {
        AndroidUtilities.runOnUIThread(() -> {
            if (up && ConnectionsManager.state == C) { state(P); state(C); }
            blips();
        }, 3_000 + r.nextInt(12_000));
    }

    void lose(int id) {
        if (id != connection) return;
        say("connection " + id + " is lost, it had carried " + carried + " of " + limit);
        up = false;
        connection++;
        state(P);
        final int next = connection;
        AndroidUtilities.runOnUIThread(() -> { if (connection == next) connect(); }, 100 + r.nextInt(900));
    }

    /** Puts so many bytes on the current connection; the answer is there when the last one is. */
    void transmit(int id, int bytes, Answer a) {
        if (id != connection || silent) return;
        final long fits = Math.min(bytes, limit - carried);
        carried += fits;
        final long from = Math.max(busyUntil, AndroidUtilities.now);
        busyUntil = from + (long) (fits / bytesPerMs);
        final long at = busyUntil + rttMs / 2 - AndroidUtilities.now;
        final int parts = (int) Math.max(1, (busyUntil - from) / 1_000);  // it trickles in
        for (int i = 1; i <= parts; i++) AndroidUtilities.runOnUIThread(() -> { if (id == connection) StatsController.received += fits / parts; }, at - (busyUntil - from) * (parts - i) / parts);
        if (fits < bytes) {
            silent = true;                                              // both ways, from here on
            AndroidUtilities.runOnUIThread(() -> lose(id), at + silenceMs);
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection) return;
            // The app hears of the connection before what came over it, or after.
            final boolean after = r.nextInt(3) == 0;
            if (ConnectionsManager.state != C && !after) state(C);
            if (a != null) say(a.rows + " chats, " + a.bytes + " bytes, over connection " + id);
            if (a != null && queue.remove(a) && !a.dropped) {
                final TLRPC.messages_Dialogs dialogs = new TLRPC.messages_Dialogs();
                for (int i = 0; i < a.rows; i++) dialogs.dialogs.add(new TLRPC.Dialog());
                a.d.run(dialogs, null);
            }
            if (ConnectionsManager.state != C && after) state(C);
        }, at);
    }

    void arrive(int id, Answer a) {
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection || silent || !toSend.remove(a)) return;
            queue.add(a);
            transmit(id, a.bytes, a);
        }, rttMs / 2 + 20);
    }

    void drop(int id, int token) {
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection || silent) return;
            toDrop.remove((Integer) token);
            queue.removeIf(a -> a.token == token);                      // what is on the way already stays on the way
        }, rttMs / 2);
    }

    // ---- what the app asks

    @Override public int send(TLObject req, RequestDelegate d) {
        final Answer a = new Answer();
        a.token = ++tokens;
        a.rows = ((TLRPC.TL_messages_getDialogs) req).limit;
        a.bytes = HEAD + a.rows * row;
        a.d = d;
        asked.add(a.rows);
        say("asks for " + a.rows);
        if (a.bytes > limit) tooLarge++;
        toSend.add(a);
        if (up && !silent) arrive(connection, a);
        return a.token;
    }

    @Override public void cancel(int token) {
        cancelled++;
        for (Iterator<Answer> it = toSend.iterator(); it.hasNext(); ) if (it.next().token == token) { it.remove(); return; }
        for (Answer a : queue) if (a.token == token) a.dropped = true;
        if (engine && silent) return;                                   // said once, into the silence
        toDrop.add(token);
        if (up && !silent) drop(connection, token);
    }

    // ---- the app: the next page when one has come, until there are 400

    void load(ChatPages pages) {
        final TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
        pages.send(req, 100, (response, error) -> {
            if (firstAt < 0) firstAt = AndroidUtilities.now;
            rows += req.limit;
            if (rows >= CHATS) allAt = AndroidUtilities.now;
            else AndroidUtilities.runOnUIThread(() -> load(pages), 200);
        });
    }

    SimChats run(long maxMs) {
        ConnectionsManager.session = this;
        ConnectionsManager.state = P;
        SharedConfig.currentProxy = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.MTPROTO, "198.51.100.7", 443, "dd0123456789abcdef0123456789abcdef", true));
        SharedConfig.proxyEnabled = true;
        connect();
        if (engine) blips();
        load(new ChatPages(0));
        for (long end = AndroidUtilities.now + maxMs; AndroidUtilities.now < end && allAt < 0; ) AndroidUtilities.advance(250);
        return this;
    }

    static String s(long ms) { return ms < 0 ? "   never" : String.format("%8.1f", ms / 1000.0); }

    public static void main(String[] args) throws Exception {
        if (args.length > 1) row = Integer.parseInt(args[1]);
        if (args.length > 4 && args[2].equals("one")) {                  // <any number> <bytes of a chat> one <KB> <seed> [tgnet]: its whole course
            verbose = true;
            final int kb = Integer.parseInt(args[3]), seed = Integer.parseInt(args[4]);
            final Random v = new Random(seed * 31L + kb);
            final SimChats c = one(args.length < 6, kb * 1_000L + v.nextInt(1_000), 20 + v.nextInt(300), 60 + v.nextInt(600), 4_000 + v.nextInt(9_000), 0, seed);
            System.out.println("asked " + c.asked + ", all " + s(c.allAt));
            return;
        }
        final int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 1;
        final int fits = (HEAD + 10 * row + SMALL) / 1_000 + 1;     // the first page, and what may come with it
        int wrong = 0;
        System.out.println("KB a connection carries | the engine: first, all 400 (s), asked, too large | tgnet's own connection: the same");
        for (int kb = 6; kb <= 80; kb += kb < 30 ? 1 : 5) {
            final StringBuilder line = new StringBuilder(String.format("%3d |", kb));
            for (boolean engine : new boolean[] {true, false}) {
                long first = 0, all = 0; int asked = 0, tooLarge = 0, never = 0;
                for (int seed = 0; seed < seeds; seed++) {
                    final Random v = new Random(seed * 31L + kb);
                    final SimChats c = one(engine, kb * 1_000L + v.nextInt(1_000), 20 + v.nextInt(300), 60 + v.nextInt(600), 4_000 + v.nextInt(9_000), 0, seed);
                    first = Math.max(first, c.firstAt < 0 ? Long.MAX_VALUE : c.firstAt); all = Math.max(all, c.allAt < 0 ? Long.MAX_VALUE : c.allAt);
                    asked = Math.max(asked, c.asked.size()); tooLarge += c.tooLarge;
                    if (c.allAt < 0) never++;
                    // Below that tgnet's own connection still finds a size that fits.
                    if (kb >= fits && (c.tooLarge > 0 || c.allAt < 0 || c.cancelled > 0) || !engine && c.allAt < 0) { wrong++; if (wrong < 12) System.out.println("  WRONG seed " + seed + ", " + c.limit + " bytes, " + (engine ? "engine" : "tgnet") + ": first " + s(c.firstAt) + ", all " + s(c.allAt) + ", asked " + c.asked); }
                }
                line.append(first == Long.MAX_VALUE ? "   never" : s(first)).append(all == Long.MAX_VALUE ? "   never" : s(all)).append(String.format("%5d%5d", asked, tooLarge)).append(never > 0 ? " (never: " + never + ")" : "").append(" |");
            }
            System.out.println(line);
        }
        System.out.println("no limit, or connections that die by themselves:");
        final Object[][] nets = {{"ordinary", 200.0, 120L, 0L}, {"far", 60.0, 900L, 0L}, {"EDGE", 15.0, 500L, 0L}, {"GPRS", 5.0, 900L, 0L}, {"2G, 12 kbit/s", 1.5, 1_200L, 0L}, {"they die after 3-9 s", 60.0, 200L, 6_000L}, {"EDGE, 4-12 s", 15.0, 500L, 8_000L}, {"GPRS, 10-30 s", 5.0, 900L, 20_000L}};
        for (Object[] n : nets) {
            final StringBuilder line = new StringBuilder(String.format("%-22s |", n[0]));
            for (boolean engine : new boolean[] {true, false}) {
                long first = 0, all = 0; int asked = 0, cancelled = 0, never = 0;
                for (int seed = 0; seed < seeds; seed++) {
                    final SimChats c = one(engine, Long.MAX_VALUE / 4, (Double) n[1], (Long) n[2], 8_000, (Long) n[3], seed);
                    first = Math.max(first, c.firstAt); all = Math.max(all, c.allAt); asked = Math.max(asked, c.asked.size()); cancelled += c.cancelled;
                    if (c.allAt < 0) never++;
                    if (c.allAt < 0 || (Long) n[3] == 0 && (c.cancelled > 0 || c.asked.size() > 9)) { wrong++; if (wrong < 12) System.out.println("  WRONG seed " + seed + ", " + n[0] + ", " + (engine ? "engine" : "tgnet") + ": all " + s(c.allAt) + ", asked " + c.asked + ", cancelled " + c.cancelled); }
                }
                line.append(s(first)).append(s(all)).append(String.format("%5d asked%4d cancelled", asked, cancelled)).append(never > 0 ? " (never: " + never + ")" : "").append(" |");
            }
            System.out.println(line);
        }
        System.out.println(wrong == 0 ? "OK" : wrong + " WRONG");
        System.exit(wrong == 0 ? 0 : 1);
    }

    /** A clean start for each: the clock and the observers are the process's. */
    static SimChats one(boolean engine, long limit, double bytesPerMs, long rttMs, long silenceMs, long diesAfterMs, long seed) throws Exception {
        AndroidUtilities.reset();
        NotificationCenter.reset();
        StatsController.received = 0;
        final SimChats c = new SimChats(engine, limit, bytesPerMs, rttMs, silenceMs, seed);
        c.diesAfterMs = diesAfterMs;
        return c.run(40 * 60_000L);
    }
}
