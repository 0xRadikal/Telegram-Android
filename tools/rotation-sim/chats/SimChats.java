package org.telegram.messenger;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.utils.network.ChatPages;
import org.telegram.utils.proxy.ProxySettings;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * The list of chats through a proxy whose connections do not last (REVIEW R236, R253): the app's own ChatPages and PageSize, against a server
 * that keeps its answers until they are acknowledged and sends them all again over every new connection, as Telegram's does (and as the lab's
 * test server does; emulator runs 51753643765, 51715287273).
 * <p>
 * Two kinds of filter. One lets so many bytes of the server pass, then nothing (16 KB: what Cloudflare saw in Russia). The other, measured from
 * inside Iran on 2026-12-28, lets so many packets of the client pass, 32 to 45, its bare acknowledgements included: 50 to 140 KB from the
 * server, the less the more is asked. There the long answers of a login are on their way beside the chats (stickers, reactions and effects of 54 to
 * 190 KB, the contacts), and the server sends them in no order one could count on: a page came over the second or third connection, whatever
 * its size (runs 52334097732 and 52319900387). One after the other, each of them cost a connection; now they make way together (engineMakeWay).
 * <p>
 * The two engines differ in what becomes of an answer that nobody wants any more. tgnet's own connection asks the server to drop it until that
 * says yes. The MTProto engine says so once: said over a connection that has fallen silent, it is lost. So the engine's next connection waits
 * until ChatPages has decided what becomes of a page (engineHoldForPages, here in wake()); before that, one in ten lists stood still for ever where
 * a connection carries 16 KB (emulator run 52385465883). And tgnet's own gives a page a new message id when requests have to begin with
 * initConnection again. It does not know the answer to the old one any more, but the server keeps it (run 52385416661): it is dropped at once. Only with the engine are long
 * answers held back that no connection carries (ConnectionsManagerEngine.cpp, engineAnswerCutOff; here in hold()), and the engine's question
 * every two seconds whether the connection is alive: with it go the receipts, and into the silence they are lost (engineSpare; here in alive()).
 * <p>
 * An answer leaves the server's queue when the client has said that it is there. The engine says so with its next request, tgnet's own
 * connection at once; over a connection that has fallen silent it is lost, and the answer comes again.
 * <p>
 * The server may put all that it has kept into one packet. When three connections in a row have brought nothing whole, the bridge to the engine
 * gives the session up for another one, for which the server has kept nothing (engineBeginAnew). And the engine sometimes connects anew without
 * a word; the bridge then counts two connections as one.
 * <p>
 * In every fourth run the list begins anew in the middle, as after a long absence (MessagesController.resetDialogs; REVIEW R247): a page of
 * the old one that is heard of afterwards would stand behind the new first page, with a gap before it. In every fourth one with tgnet's own
 * connection the filter comes on while the list is loading.
 * <p>
 * Wrong is: chats that never come though the pinned ones and three others would fit twice; a page of the old list; more or other pages than Telegram's own where
 * nothing is cut, but for the small first one; and where the client's packets are counted, a list that takes longer than Telegram's own.
 */
public final class SimChats implements ConnectionsManager.Session {
    static final int C = ConnectionsManager.ConnectionStateConnected, P = ConnectionsManager.ConnectionStateConnectingToProxy;
    static final int HEAD = 200, CHATS = 400, PAD = 12 + 16 * 15, SEGMENTS = 2_900; // two full segments: one bare acknowledgement
    static final long NONE = Long.MAX_VALUE / 4;
    static int row = 510;         // bytes of a chat, packed: 100 of a real account were 51 KB; with long last messages two or three times as much
    static final int SMALL = 900; // config and pinned chats come before the list, some at a time
    /** What a login of a real account asks for beside the chats: about stickers, reactions and effects; and else, the contacts first (runs p57 to p60). */
    static final int[] STICKERS = {190_000, 158_000, 139_000, 105_000, 99_000, 71_000, 54_000}, OTHERS = {95_000, 25_000, 12_000};

    /** An answer that the server keeps until it has arrived. */
    private static final class Answer {
        int token, rows, bytes, cuts, held;
        boolean other, stickers, dropped, there;
        long sentAt = Long.MAX_VALUE;
        RequestDelegate d;
    }

    static final int PINNED = 5;

    // The network
    final boolean engine;
    final Random r;
    long limit = NONE;            // bytes from the server that one connection carries
    boolean packets;              // or 32 to 45 packets of the client
    long limitFrom;               // the filter comes on only then: pages were large already
    double bytesPerMs = 60;
    long rttMs = 200, silenceMs = 6_000;  // so long until a connection that has fallen silent is given up: with tgnet's own; the engine: silence()
    long diesAfterMs;             // connections that die by themselves; 0: they do not
    boolean busy;                 // the long answers of a login come beside
    boolean own;                  // Telegram without this change: 100 at once, whatever becomes of them
    boolean twoIds;               // the first long page has been sent twice, under two message ids
    long replacedAt;              // the engine connects anew by itself, without a word (new addresses came); 0: it does not
    boolean packs;                // the server puts all that it has kept into one packet
    long before;                  // what that connection had carried: the bridge counts it with the next one's
    static final boolean WAITS = true, DROPS_THE_OLD_ID = true, BEGINS_ANEW = true, TOGETHER = true, SAYS_IT_AGAIN = true;   // for mutate.py
    int vain;                     // connections in a row that have carried a good deal, and brought nothing whole that was new
    boolean brought;

    final List<Answer> toAck = new ArrayList<>();       // they are there, and the server does not know it yet
    final List<Answer> told = new ArrayList<>();        // said over this connection; whether the server has heard it nobody knows
    final List<Answer> queue = new ArrayList<>();       // kept by the server
    final List<Answer> aside = new ArrayList<>();       // asked for beside the main connection
    final List<Answer> toSend = new ArrayList<>();      // requests that have not reached it yet
    final List<Integer> toDrop = new ArrayList<>();
    final List<Integer> asked = new ArrayList<>();
    final ArrayDeque<Long> ends = new ArrayDeque<>();
    int connection, tokens, cancelled, silences, left, losses;
    long carried, busyUntil, since; // since: when the last connection ended
    int smallLeft = 4;
    boolean up, full;             // full: nothing more fits; both ways are silent from silentAt on
    long silentAt = Long.MAX_VALUE;
    Answer cutIn;
    long cutBytes;
    final List<Object[]> wire = new ArrayList<>(); // over this connection: from when on, how many bytes, whose

    // The app
    boolean pinnedThere, waitsForPinned;
    int rows, lists, old;         // lists: how often it began anew; old: pages of the one before that were heard of
    long firstAt = -1, allAt = -1;
    long anewAtMs;                // the list begins anew; 0: it does not
    boolean anewWithPage;         // what makes it do so comes in the same packet as a page

    SimChats(boolean engine, long seed) { this.engine = engine; this.r = new Random(seed); weights = seed * 1_000_003L; AppGlobalConfig.engine = engine; }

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
        if (sways > 0 && limit < NONE) {
            if (mean == 0) mean = limit;
            limit = (long) (mean * (1 - sways + 2 * sways * r.nextDouble()));
        }
        full = false;
        cutIn = null;
        wire.clear();
        silentAt = Long.MAX_VALUE;
        busyUntil = AndroidUtilities.now;
        left = 32 + r.nextInt(14) - 5;                                   // its first packets are the greeting's
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection) return;
            up = true;
            if (smallLeft > 0) smallLeft--;
            if (smallLeft > 0 || id == 1) transmit(id, SMALL, null);
            // The client's first packet: by it the server knows whose connection this is. What it had kept goes out first, also what
            // the packet says is not wanted any more.
            if (measured) {
                queue.removeAll(toAck);
                toAck.clear();
                queue.removeIf(a -> toDrop.contains(a.token));
                toDrop.clear();
                updates(id);
            }
            final List<Answer> kept = new ArrayList<>(queue);
            if (busy) Collections.shuffle(kept, r);
            if (measured && !kept.isEmpty()) {
                transmit(id, 28 * kept.size(), null);
                AndroidUtilities.runOnUIThread(() -> { for (Answer a : kept) if (queue.contains(a) && !a.dropped) transmit(id, a.bytes, a); }, rttMs);
            } else
            if (packs && kept.size() > 1) transmitTogether(id, kept);
            else for (Answer a : kept) transmit(id, a.bytes, a);
            queue.removeAll(toAck);
            toAck.clear();
            for (int t : new ArrayList<>(toDrop)) {
                toDrop.remove((Integer) t);
                queue.removeIf(a -> a.token == t);
            }
            for (Answer a : new ArrayList<>(toSend)) {
                toSend.remove(a);
                queue.add(a);
                a.sentAt = Math.min(a.sentAt, AndroidUtilities.now);
                transmit(id, a.bytes, a);
            }
            transmit(id, 60, null);                                      // the answer to its ping
            if (engine) alive(id);
        }, rttMs);
        if (diesAfterMs > 0) AndroidUtilities.runOnUIThread(() -> { if (id == connection) lose(id); }, diesAfterMs / 2 + (long) (r.nextDouble() * diesAfterMs));
    }

    /**
     * An online session's connection: Telegram's own always is one, and is given up after 5 s of silence. With the bridge's rule not after two
     * connections have fallen silent: then nothing is asked, the receipts wait for the next connection, and the bridge itself gives the silent
     * one up, 4 s and up to 3 more after the last bytes.
     */
    boolean online() {
        return own || silences < 2;
    }

    void alive(int id) {
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection || !up) return;
            if (online()) { tellServer(); packet(id); }
            alive(id);
        }, 2_000);
    }

    /** The server sends the page in one packet with all else that it has kept, and the engine cannot say what was on its way (REVIEW R259): so often, of all lost connections. */
    double mute;
    /**
     * So many bytes have the chats from here on. No two weigh the same: of two real accounts half had 330 bytes or less, one in ten more than 1,200, and one in a
     * hundred more than 3,400 (unpacked), so that one page of 77 had 42 KB, and the next one never came (REVIEW R271, private run p116). With the same mean, `row`.
     */
    int weight(int from, int n) {
        double sum = 0;
        for (int i = from; i < from + n; i++) sum += Math.min(HEAVIEST, row * Math.exp(SPREAD * new Random(weights + i * 7_919L).nextGaussian() - SPREAD * SPREAD / 2));
        return (int) sum;
    }

    static final double SPREAD = 1.05, HEAVIEST = 8_000;              // of 6,000 real chats the heaviest had 17 KB, 8 packed
    private final long weights;

    /**
     * The server as the real one is (measured on 2026-12-29, REVIEW R273): the receipts in the first packet of a connection count at once, and of a long answer that it has begun to
     * send over another one it only says that there is one; it comes when it is asked for, a round trip later. The other server sends all it has kept, first of all, maybe in one packet.
     */
    boolean measured;
    /** So many bytes of updates a second come over the main connection, and wait while there is none. */
    double updates;
    /** Once two connections have fallen silent, each page comes beside the main connection, over one of its own that has carried nothing (REVIEW R273). */
    boolean beside;
    long updatedAt;

    void updates(int id) {
        if (updates <= 0 || id != connection || !up) return;
        final int bytes = (int) Math.min(200_000, (AndroidUtilities.now - updatedAt) * updates / 1_000);
        updatedAt = AndroidUtilities.now;
        for (int left = bytes; left > 0; left -= 700) transmit(id, Math.min(left, 700), null);
        AndroidUtilities.runOnUIThread(() -> updates(id), 200);
    }

    /** A connection for this page alone. */
    void alone(Answer a) {
        long fits = a.bytes + PAD;
        if (packets) fits = Math.min(fits, (long) (32 + r.nextInt(14) - 5) * SEGMENTS);
        fits = Math.min(fits, (long) (limit * (1 - sways + 2 * sways * r.nextDouble())));
        final long at = 3 * rttMs + (long) (fits / bytesPerMs), carried = fits;
        if (fits >= a.bytes + PAD) {
            AndroidUtilities.runOnUIThread(() -> {
                if (a.dropped) return;
                a.there = true;
                say(a.rows + " chats, " + a.bytes + " bytes, alone");
                final TLRPC.messages_Dialogs dialogs = new TLRPC.messages_Dialogs();
                for (int i = 0; i < a.rows; i++) dialogs.dialogs.add(new TLRPC.Dialog());
                a.d.run(dialogs, null);
            }, at);
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (a.dropped) return;
            say("alone, and cut off after " + carried + " of " + a.bytes);
            losses++;
            ConnectionsManager.lastConnectionBytes = carried + (carried >= 16 * 1024 ? (long) a.bytes << 32 : 0);
            AndroidUtilities.runOnUIThread(() -> { if (!a.dropped) alone(a); }, 200);      // unless ChatPages asks for fewer
        }, at + 4_000 + r.nextInt(3_000));
    }

    /** No two connections carry quite the same: so much more or less, as a part of the whole. */
    double sways;
    long mean;
    /** The archive is asked for beside the pages of the list, and waited for with them (REVIEW R269): so many chats are in it, -1: nobody asks. */
    int archived = -1;
    boolean archiveThere;
    /** So many times the word that a page is not wanted any more gets lost (the engine says it once for each page) (REVIEW R253): the server sends that page first for ever. */
    int deaf;

    /** The engine says "connecting" for a moment now and then, and has lost nothing (55 of 114 such moments in the lab's logs were under 100 ms). */
    void blips() {
        AndroidUtilities.runOnUIThread(() -> {
            if (up && ConnectionsManager.state == C) { state(P); state(C); }
            blips();
        }, 3_000 + r.nextInt(12_000));
    }

    void lose(int id) {
        if (id != connection) return;
        if (cutIn == null) for (Object[] w : wire) {                     // it died by itself: what was on its way?
            final long from = (Long) w[0] + rttMs / 2, there = Math.max(0, Math.min((Long) w[1], (long) ((AndroidUtilities.now - from) * bytesPerMs)));
            if (there < (Long) w[1]) { carried -= (Long) w[1] - there; if (there > 0) { cutIn = (Answer) w[2]; cutBytes = there; } }
        }
        say("connection " + id + " is lost, it had carried " + carried);
        // Which answer it is in the middle of, and so its size, tgnet's own connection sees from its first bytes, the engine says it once 16 KB are there.
        ConnectionsManager.lastConnectionBytes = before + carried + (cutIn != null && cutIn.rows > 0 && !(mute > 0 && r.nextDouble() < mute) && cutBytes >= (engine ? 16 * 1024 : 104) ? (long) cutIn.bytes << 32 : 0);
        before = 0;
        // tgnet's own connection says it once more with the first packet of the next one (REVIEW R270): said into the silence it had not been heard.
        if (!engine && !own && SAYS_IT_AGAIN) for (Answer a : told) if (queue.contains(a) && !toAck.contains(a)) toAck.add(a);
        told.clear();
        losses++;
        up = false;
        silentAt = Long.MAX_VALUE;
        connection++;
        if (carried >= 8 * 1024) vain = brought ? 0 : vain + 1;
        brought = false;
        hold();
        if (engine && !own && BEGINS_ANEW && vain >= 3) {                // the bridge gives the session up, and the server forgets what it has kept for it
            say("a new session");
            vain = 0;
            givenUp++;
            for (Answer a : new ArrayList<>(queue)) if (!a.there && !a.dropped) toSend.add(a);
            queue.clear();
            toAck.clear();
            toDrop.clear();
        }
        state(P);
        // tgnet connects again within the same millisecond, and is "connected" with the first answer (emulator run 51788174420). So does the
        // bridge to the engine, but for a page of chats. Telegram's own engine takes its time.
        if (engine && !own && WAITS && carried >= 8 * 1024 && (cutIn != null && cutIn.rows > 0 || queue.stream().anyMatch(a -> a.rows > 0 && !a.there && !a.dropped))) wake(connection, AndroidUtilities.now, -1);
        else again(connection, r.nextInt(engine && own ? 1_000 : 10));
    }

    void again(int next, long afterMs) { AndroidUtilities.runOnUIThread(() -> { if (connection == next) connect(); }, afterMs); }

    /** ChatPages looks ten times a second; what it asks for and cancels then takes a moment to get to the network thread. A second at most. */
    void wake(int next, long since, long decidedAt) {
        AndroidUtilities.runOnUIThread(() -> {
            if (connection != next) return;
            final long now = AndroidUtilities.now, decided = decidedAt < 0 && ConnectionsManager.lastConnectionBytes == 0 ? now : decidedAt;
            if (now - since < 1_000 && (decided < 0 || now - decided < 30)) wake(next, since, decided);
            else connect();
        }, 20);
    }

    /** As the bridge to the engine does it: what does not fit into a connection waits for a minute, then for two ... */
    void hold() {
        if (!engine || own) return;
        silences++;
        if (carried >= 8 * 1024) { ends.addLast(carried); if (ends.size() > 8) ends.removeFirst(); }
        final Answer a = cutIn;
        final long began = since;
        since = AndroidUtilities.now;
        if (beside && silences == 2) for (List<Answer> l : new List[] {new ArrayList<>(queue), new ArrayList<>(toSend)}) for (Answer w : (List<Answer>) l) if (w.rows > 0 && !w.there && !w.dropped && !aside.contains(w)) {
            queue.remove(w);
            toSend.remove(w);
            aside.add(w);
            alone(w);
        }
        if (silences < 2 || ends.isEmpty()) return;
        final boolean loading = asked.size() > 0 && allAt < 0;           // the others make way for the chats
        // Stickers and effects together (engineMakeWay), all that have been waiting since before this connection began.
        if (TOGETHER) for (Answer b : new ArrayList<>(queue)) if (b.stickers && !b.there && !b.dropped && b.sentAt < began) holdBack(b);
        if (a == null || !a.other || a.there || a.dropped) return;
        final double most = loading ? ends.stream().mapToLong(l -> l).average().orElse(0) : Collections.max(ends);
        if (++a.cuts < (a.held > 0 || a.stickers && TOGETHER ? 1 : a.bytes <= most ? 3 : loading ? 1 : 2)) return;
        holdBack(a);
    }

    void holdBack(Answer a) {
        a.cuts = 0;
        a.dropped = true;
        toDrop.add(a.token);
        say("held back: " + a.bytes);
        final Answer again = new Answer();
        again.other = true;
        again.stickers = a.stickers;
        again.bytes = a.bytes;
        again.held = a.held + 1;
        again.token = ++tokens;
        AndroidUtilities.runOnUIThread(() -> { toSend.add(again); if (up) arrive(connection, again); }, Math.min(600, 60 << Math.min(a.held, 6)) * 1_000L);
    }

    /** The server may put all that it has kept into one packet: it comes whole, or nothing of it does (emulator run 52396260756, 24 KB). */
    void transmitTogether(int id, List<Answer> kept) {
        final Answer all = new Answer();
        for (Answer a : kept) all.bytes += a.bytes;
        all.d = (response, error) -> { for (Answer a : kept) arrived(id, a); };
        transmit(id, all.bytes, all);
    }

    /** An answer is there, whole: the server has to hear that, and the app gets it if it still wants it. */
    void arrived(int id, Answer a) {
        say((a.other ? "something else" : a.rows == 0 ? "the pinned chats" : a.rows + " chats") + ", " + a.bytes + " bytes, over connection " + id + (a.there ? ", again" : ""));
        if (queue.contains(a)) {
            toAck.add(a);
            if (!engine) AndroidUtilities.runOnUIThread(this::tellServer, 1);
        }
        if (a.there || a.dropped) return;
        a.there = brought = true;
        if (a.d != null) {
            final TLRPC.messages_Dialogs dialogs = new TLRPC.messages_Dialogs();
            for (int i = 0; i < a.rows; i++) dialogs.dialogs.add(new TLRPC.Dialog());
            a.d.run(dialogs, null);
        }
        if (anewWithPage && a.rows >= 12 && lists == 0) { ConnectionsManager.state = C; beginAnew.run(); }
    }

    /**
     * Puts so many bytes on the current connection; the answer is there when the last one is. Every packet has a padding of its own
     * (MTProto 2.0: 12 to 1024 bytes): without that, a limit that is met by some bytes is met in the same way for ever.
     */
    void transmit(int id, int size, Answer a) {
        if (id != connection || full) return;
        final int bytes = size + PAD - 16 * r.nextInt(16);
        long fits = bytes;
        if (AndroidUtilities.now >= limitFrom) {
            if (packets) fits = Math.min(bytes, (long) Math.max(0, left) * SEGMENTS);
            fits = Math.max(0, Math.min(fits, limit - carried));
        }
        carried += fits;
        if (packets) left -= (int) ((fits + SEGMENTS - 1) / SEGMENTS);
        final long from = Math.max(busyUntil, AndroidUtilities.now);
        busyUntil = from + (long) (fits / bytesPerMs);
        wire.add(new Object[] {from, fits, a});
        final long at = busyUntil + rttMs / 2 - AndroidUtilities.now;
        if (fits < bytes) {
            full = true;
            cutIn = a;
            cutBytes = fits;
            silentAt = busyUntil;                                       // both ways, from here on
            AndroidUtilities.runOnUIThread(() -> lose(id), at + silence());
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection) return;
            // The app hears of the connection before what came over it, or after.
            final boolean after = r.nextInt(3) == 0;
            if (ConnectionsManager.state != C && !after) state(C);
            if (a != null) arrived(id, a);
            if (ConnectionsManager.state != C && after) state(C);
        }, at);
    }

    boolean silent() { return AndroidUtilities.now >= silentAt; }

    long silence() { return !engine ? silenceMs : online() ? 5_300 : 4_000 + r.nextInt(3_000); }

    /** A packet of the client's: it counts, too. */
    void packet(int id) {
        if (!packets || id != connection || full || AndroidUtilities.now < limitFrom || --left > 0) return;
        full = true;
        silentAt = AndroidUtilities.now;
        AndroidUtilities.runOnUIThread(() -> lose(id), silence());
    }

    /** With the client's next packet: what is there. Into the silence it is lost, and the server sends it all again. */
    void tellServer() {
        final List<Answer> said = new ArrayList<>(toAck);
        final int id = connection;
        if (said.isEmpty() || !up) return;
        toAck.clear();
        told.addAll(said);
        packet(id);
        if (!silent()) AndroidUtilities.runOnUIThread(() -> { if (id == connection) queue.removeAll(said); }, rttMs / 2);
    }

    void arrive(int id, Answer a) {
        tellServer();
        packet(id);
        if (silent()) return;
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection || !toSend.remove(a)) return;
            queue.add(a);
            a.sentAt = Math.min(a.sentAt, AndroidUtilities.now);
            transmit(id, a.bytes, a);
        }, rttMs / 2 + 20);
    }

    void drop(int id, int token) {
        if (engine) toDrop.remove((Integer) token);                     // said once, whatever becomes of it
        if (deaf > 0) { deaf--; return; }
        if (silent()) return;
        AndroidUtilities.runOnUIThread(() -> {
            if (id != connection || silent()) return;                   // lost on its way
            toDrop.remove((Integer) token);
            queue.removeIf(a -> a.token == token);                      // what is on the way already stays on the way
        }, rttMs / 2);
    }

    // ---- what the app asks

    @Override public int send(TLObject req, RequestDelegate d) {
        final Answer a = new Answer();
        a.token = ++tokens;
        final boolean archive = ((TLRPC.TL_messages_getDialogs) req).folder_id == 1;
        a.rows = archive ? Math.min(archived, ((TLRPC.TL_messages_getDialogs) req).limit) : ((TLRPC.TL_messages_getDialogs) req).limit;
        a.bytes = archive && a.rows == 0 ? 40 : HEAD + weight(archive ? 10_000 : rows, a.rows);
        a.d = d;
        if (!archive) asked.add(a.rows);
        say("asks for " + a.rows + (archive ? " of the archive" : ""));
        if (beside && engine && !own && silences >= 2) {
            aside.add(a);
            alone(a);
            return a.token;
        }
        toSend.add(a);
        if (up) arrive(connection, a);
        if (twoIds && !engine && a.rows == 100) {
            twoIds = false;
            AndroidUtilities.runOnUIThread(() -> {
                if (a.there || a.dropped || !queue.contains(a)) return;
                say("asks for " + a.rows + " again, under another message id");
                final Answer b = new Answer();
                b.token = a.token;
                b.rows = a.rows;
                b.bytes = a.bytes;
                b.d = d;
                a.token = -a.token;
                a.dropped = true;                                      // whether it comes or not
                toSend.add(b);
                if (up) arrive(connection, b);
                if (!DROPS_THE_OLD_ID) return;
                toDrop.add(a.token);
                if (up) drop(connection, a.token);
            }, rttMs + 50 + r.nextInt(600));
        }
        return a.token;
    }

    /** They are asked for beside the first page, and all at once. */
    void askPinned() {
        final Answer a = new Answer();
        final int list = lists;
        a.token = ++tokens;
        a.bytes = HEAD + PINNED * row;
        a.d = (response, error) -> {
            if (list != lists) return;
            pinnedThere = true;
            if (waitsForPinned) next.run();
        };
        pinnedThere = waitsForPinned = false;
        toSend.add(a);
        if (up) arrive(connection, a);
    }

    Runnable next, beginAnew;

    @Override public void cancel(int token) {
        cancelled++;
        for (Answer a : aside) if (a.token == token) { a.dropped = true; return; }
        if (toSend.removeIf(a -> a.token == token)) return;             // it has not been sent yet
        for (Answer a : queue) if (a.token == token) a.dropped = true;
        toDrop.add(token);
        if (up) drop(connection, token);
    }

    // ---- the app: the next page when one has come, until there are 400

    void load(ChatPages pages) {
        final TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
        final int list = lists;
        final RequestDelegate come = (response, error) -> {
            if (list != lists) {
                say("a page of the old list");
                old++;
                return;
            }
            if (firstAt < 0) firstAt = AndroidUtilities.now;
            rows += req.limit;
            next = () -> {
                if (rows >= CHATS) allAt = AndroidUtilities.now;
                else AndroidUtilities.runOnUIThread(() -> { if (list == lists) load(pages); }, 200);
            };
            // A list that has begun anew is there when both have come (completeDialogsReset); at the login each comes by itself.
            waitsForPinned = !pinnedThere && (lists > 0 || rows >= CHATS);
            if (!waitsForPinned) next.run();
        };
        if (own) { req.limit = 100; send(req, come); }
        else pages.send(req, 100, rows == 0 && lists == 0, come);
    }

    void askArchive(ChatPages pages) {
        final TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
        req.folder_id = 1;
        pages.send(req, 100, true, (response, error) -> archiveThere = true);
    }

    void beginAnew(ChatPages pages) {
        if (allAt >= 0) return;
        // An answer brings it (differenceTooLong), so Telegram is connected at that moment. A model that let it begin at any time found a
        // page that was never called late, as no connection was ever "connected" again; the app did not have that (run 52229013379).
        if (ConnectionsManager.state != C) {
            AndroidUtilities.runOnUIThread(() -> beginAnew(pages), 100);
            return;
        }
        say("the list begins anew");
        lists++;
        rows = 0;
        pages.cleanup();
        askPinned();
        load(pages);
        // The screen asks for the archive again when it draws the new list (DialogsActivity.checkListLoad).
        if (!archiveThere) AndroidUtilities.runOnUIThread(() -> askArchive(pages), 100 + r.nextInt(3_000));
    }

    /** A clean start for each: the clock and the observers are the process's. */
    SimChats run() throws Exception {
        AndroidUtilities.reset();
        NotificationCenter.reset();
        ConnectionsManager.lastConnectionBytes = 0;
        ConnectionsManager.session = this;
        ConnectionsManager.state = P;
        SharedConfig.currentProxy = new SharedConfig.ProxyInfo(new ProxySettings(ProxySettings.Type.MTPROTO, "198.51.100.7", 443, "dd0123456789abcdef0123456789abcdef", true));
        SharedConfig.proxyEnabled = true;
        connect();
        if (engine) blips();
        final ChatPages pages = new ChatPages(0);
        askPinned();
        load(pages);
        if (busy) for (int i = 0; i < STICKERS.length + OTHERS.length; i++) {
            final Answer a = new Answer();
            a.other = true;
            a.stickers = i < STICKERS.length;
            a.bytes = a.stickers ? STICKERS[i] : OTHERS[i - STICKERS.length];
            a.token = ++tokens;
            AndroidUtilities.runOnUIThread(() -> { toSend.add(a); if (up) arrive(connection, a); }, 200 + r.nextInt(2_000));
        }
        beginAnew = () -> beginAnew(pages);
        if (archived >= 0) AndroidUtilities.runOnUIThread(() -> askArchive(pages), 1_000 + r.nextInt(12_000));
        else archiveThere = true;
        if (replacedAt > 0) AndroidUtilities.runOnUIThread(() -> {
            if (!up) return;
            say("connection " + connection + " is replaced, it had carried " + carried);
            before = carried;
            up = false;
            silentAt = Long.MAX_VALUE;
            again(++connection, 10);
        }, replacedAt);
        if (anewAtMs > 0 && !anewWithPage) AndroidUtilities.runOnUIThread(beginAnew, anewAtMs);
        for (long end = 40 * 60_000L; AndroidUtilities.now < end && (allAt < 0 || !archiveThere); ) AndroidUtilities.advance(250);
        return this;
    }

    // ---- all of it

    interface World { void set(SimChats c, Random v); }

    /** The engine and tgnet's own connection, with so many seeds each: the slowest and the median. */
    static final class Sum {
        final List<Long> first = new ArrayList<>(), all = new ArrayList<>();
        int never, asked, cancelled;
        void add(SimChats c) {
            first.add(c.firstAt < 0 ? NONE : c.firstAt); all.add(c.allAt < 0 ? NONE : c.allAt);
            asked = Math.max(asked, c.asked.size()); cancelled += c.cancelled;
            if (c.allAt < 0) never++;
        }
        static long median(List<Long> l) { final List<Long> s = new ArrayList<>(l); Collections.sort(s); return s.get(s.size() / 2); }
        static String s(long ms) { return ms >= NONE ? "   never" : String.format("%8.1f", ms / 1000.0); }
        public String toString() { return s(median(first)) + s(Collections.max(first)) + s(median(all)) + s(Collections.max(all)) + String.format("%5d%6d", asked, cancelled) + (never > 0 ? " (never: " + never + ")" : ""); }
    }

    static SimChats one(boolean engine, int seed, World w, boolean own) throws Exception {
        final SimChats c = new SimChats(engine, seed);
        c.own = own;
        w.set(c, new Random(seed * 31L + 7));
        if (c.limit < NONE && seed % 4 == 1 && !engine) c.limitFrom = 1_000 + new Random(seed * 31).nextInt(6_000);
        c.twoIds = seed % 5 == 2;
        c.packs = seed % 2 == 0 && c.limit < NONE;                       // but not answers of 200 KB: then Telegram's own would never load a chat in Iran
        if (engine && !own && seed % 3 == 1) c.replacedAt = 300 + new Random(seed * 101L).nextInt(3_000);
        if (!own) { c.anewWithPage = seed % 8 == 7; c.anewAtMs = seed % 4 == 3 ? 200 + new Random(seed * 7919).nextInt(40_000) : 0; }
        return c.run();
    }

    static World carries(int kb) {
        return (c, v) -> {
            c.limit = kb * 1_000L + v.nextInt(1_000); c.bytesPerMs = 20 + v.nextInt(300); c.rttMs = 12 + v.nextInt(650); c.silenceMs = 4_000 + v.nextInt(9_000);
            // A proxy nearby, on a quick link: the connection is there, and full again, before anybody could say anything.
            if (v.nextInt(3) == 0) { c.bytesPerMs = 300 + v.nextInt(500); c.rttMs = 12 + v.nextInt(70); }
        };
    }

    static final World IRAN = (c, v) -> { c.packets = true; c.busy = true; c.bytesPerMs = 30 + v.nextInt(200); c.rttMs = 150 + v.nextInt(700); c.silenceMs = c.engine ? 5_000 + v.nextInt(2_000) : 8_000 + v.nextInt(10_000); };

    static World net(double bytesPerMs, long rttMs, long diesAfterMs) { return (c, v) -> { c.bytesPerMs = bytesPerMs; c.rttMs = rttMs; c.diesAfterMs = diesAfterMs; c.silenceMs = 8_000; }; }

    static int wrong, givenUp;

    static void wrong(SimChats c, int seed, String where, String why) {
        if (++wrong < 14) System.out.println("  WRONG seed " + seed + ", " + where + ", " + (c.engine ? "engine" : "tgnet") + ": " + why + "; first " + Sum.s(c.firstAt < 0 ? NONE : c.firstAt).trim() + ", all " + Sum.s(c.allAt < 0 ? NONE : c.allAt).trim() + ", asked " + c.asked);
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 1) row = Integer.parseInt(args[1]);
        if (args.length > 4 && args[2].equals("one")) {                  // <any number> <bytes of a chat> one <KB, or 0: Iran> <seed> [tgnet] [own] [archive]: its whole course
            verbose = true;
            final int kb = Integer.parseInt(args[3]), seed = Integer.parseInt(args[4]);
            final String more = String.join(" ", args).substring(0);
            final World w = kb == 0 ? IRAN : carries(kb);
            final SimChats c = one(!more.contains("tgnet"), seed, more.contains("archive") ? (x, v) -> { w.set(x, v); x.archived = seed % 2 * 50; } : w, more.contains("own"));
            System.out.println("asked " + c.asked + ", first " + Sum.s(c.firstAt < 0 ? NONE : c.firstAt).trim() + " s, all " + Sum.s(c.allAt < 0 ? NONE : c.allAt).trim() + " s, " + c.losses + " connections lost");
            return;
        }
        final int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 1;
        // The pinned chats, three others and what may come with them, and all of that twice: the word that it is there may have been lost.
        final int fits = 2 * ((2 * HEAD + (PINNED + 3) * row + SMALL + 4 * PAD) / 1_000 + 1);
        System.out.println("                       | first chats, median and slowest (s), all 400, pages, cancelled: the engine | tgnet's own connection");
        System.out.println("so many KB a connection:");
        for (int kb = 6; kb <= 80; kb += kb < 24 ? 2 : kb < 40 ? 4 : kb < 60 ? 5 : 10) {
            final StringBuilder line = new StringBuilder(String.format("%19d KB |", kb));
            givenUp = 0;
            for (boolean engine : new boolean[] {true, false}) {
                final Sum sum = new Sum();
                for (int seed = 0; seed < seeds; seed++) {
                    final SimChats c = one(engine, seed, carries(kb), false);
                    sum.add(c);
                    if (kb >= fits && c.allAt < 0) wrong(c, seed, kb + " KB", "they never come");
                    if (c.old > 0) wrong(c, seed, kb + " KB", "a page of the old list");
                }
                line.append(sum).append(" |");
            }
            System.out.println(line.append(" sessions given up: ").append(givenUp));
            // It is the last resort. Who waits with the next connection until it is decided what becomes of the page does not need it.
            if (kb >= 28 && kb < 48 && givenUp * 25 > 2 * seeds) { wrong++; System.out.println("  WRONG: " + kb + " KB, " + givenUp + " sessions of " + seeds + " are given up"); }
        }
        System.out.println("the engine cannot say what was cut off (REVIEW R259):");
        for (int kb = 30; kb <= 150; kb += kb < 60 ? 6 : 30) {            // 150: Iran, by packets
            final Sum[] sum = {new Sum(), new Sum(), new Sum()};         // never, now and then, always
            final World w = kb == 150 ? IRAN : carries(kb);
            for (int how = 0; how < 3; how++) for (int seed = 0; seed < seeds; seed++) {
                final double mute = 1 - how / 2.0;
                final SimChats c = one(true, seed, (x, v) -> { w.set(x, v); x.mute = mute; }, false);
                sum[how].add(c);
                if (kb >= fits && c.allAt < 0) wrong(c, seed, kb + " KB, " + new String[] {"untold", "told now and then", "told"}[how], "they never come");
            }
            System.out.println((kb == 150 ? "                  Iran |" : String.format("%19d KB |", kb)) + sum[0] + " | now and then:" + sum[1] + " | always:" + sum[2] + " |");
            // To feel one's way takes longer than to know it. But not many times as long (with heavy chats it was fifteen times).
            for (int how = 0; how < 2; how++) if (kb >= fits && Sum.median(sum[how].all) > 2.5 * Sum.median(sum[2].all)) { wrong++; System.out.println("  WRONG: " + kb + " KB, too long to feel one's way"); }
        }
        System.out.println("the archive is asked for beside them (REVIEW R269): nothing is in it, or fifty chats:");
        for (int kb = 24; kb <= 90; kb += kb < 60 ? 6 : 15) {
            final StringBuilder line = new StringBuilder(String.format("%19d KB |", kb));
            for (boolean engine : new boolean[] {true, false}) {
                final Sum sum = new Sum(), alone = new Sum();
                final World w = carries(kb);
                for (int i = 0; i < seeds; i++) {
                    final int seed = i, archived = i % 2 * 50;
                    final SimChats c = one(engine, seed, (x, v) -> { w.set(x, v); x.archived = archived; x.sways = seed % 3 * .05; }, false);
                    sum.add(c);
                    alone.add(one(engine, seed, (x, v) -> { w.set(x, v); x.sways = seed % 3 * .05; }, false));
                    if (kb >= fits && (c.allAt < 0 || !c.archiveThere)) wrong(c, seed, kb + " KB, with the archive", c.allAt < 0 ? "they never come" : "the archive never comes");
                }
                line.append(sum).append(" |");
                if (kb >= fits && Sum.median(sum.all) > 1.8 * Sum.median(alone.all)) { wrong++; System.out.println("  WRONG: " + kb + " KB, " + (engine ? "engine" : "tgnet") + ": much slower with the archive beside, " + Sum.s(Sum.median(alone.all)).trim() + " s without it"); }
            }
            System.out.println(line);
        }
        System.out.println("and the word that a page is not wanted any more gets lost:");
        for (int kb = 36; kb <= 48; kb += 6) {
            final Sum sum = new Sum();
            final World w = carries(kb);
            givenUp = 0;
            for (int seed = 0; seed < seeds; seed++) {
                final SimChats c = one(true, seed, (x, v) -> { w.set(x, v); x.deaf = 99; }, false);
                sum.add(c);
                if (c.allAt < 0) wrong(c, seed, kb + " KB, unheard", "they never come");
            }
            System.out.println(String.format("%19d KB |", kb) + sum + " | sessions given up: " + givenUp);
        }
        System.out.println("the server as it was measured, and the updates of a big account (3.5 KB a second) beside the answers of a login, behind Iran's filter (REVIEW R273):");
        final Sum[] big = {new Sum(), new Sum(), new Sum()};                 // the page beside the main connection; over it; Telegram's own
        for (int how = 0; how < 3; how++) for (int seed = 0; seed < 2 * seeds; seed++) {
            final boolean beside = how == 0;
            final SimChats c = one(true, seed, (x, v) -> { IRAN.set(x, v); x.measured = true; x.updates = 3_500; x.beside = beside; x.sways = .3; }, how == 2);
            big[how].add(c);
            if (beside && c.allAt < 0) wrong(c, seed, "a big account", "they never come");
        }
        System.out.println("           beside it |" + big[0] + " |\n         over it, too |" + big[1] + " |\n       Telegram's own |" + big[2] + " |");
        if (Sum.median(big[0].all) > 45_000 || 2 * Sum.median(big[0].all) > Sum.median(big[1].all)) { wrong++; System.out.println("  WRONG: that is what it is for"); }
        System.out.println("and where a connection of its own carries less than a page:");
        for (int kb = 10; kb <= 60; kb += 10) {
            final Sum sum = new Sum();
            final World w = carries(kb);
            for (int seed = 0; seed < seeds; seed++) {
                final SimChats c = one(true, seed, (x, v) -> { w.set(x, v); x.measured = true; x.updates = 1_000; x.beside = true; x.sways = .2; }, false);
                sum.add(c);
                if (c.allAt < 0) wrong(c, seed, kb + " KB, beside", "they never come");
            }
            System.out.println(String.format("%19d KB |", kb) + sum + " |");
        }
        System.out.println("32 to 45 packets of the client, and the long answers of a login beside (Iran, 2026-12-28); then Telegram without this change:");
        final Sum[] ours = {new Sum(), new Sum()}, theirs = {new Sum(), new Sum()};
        for (int e = 0; e < 2; e++) for (int seed = 0; seed < 4 * seeds; seed++) {
            if (seed % 4 == 3) continue;                                 // the list begins anew: nothing to compare with
            final SimChats c = one(e == 0, seed, IRAN, false);
            ours[e].add(c);
            theirs[e].add(one(e == 0, seed, IRAN, true));
        }
        for (Sum[] s : new Sum[][] {ours, theirs}) System.out.println((s == ours ? "                  ours |" : "       Telegram's own |") + s[0] + " |" + s[1] + " |");
        // One page more than Telegram's own, for the small first one.
        for (int e = 0; e < 2; e++) if (ours[e].never > theirs[e].never + seeds / 25 || Sum.median(ours[e].all) > (e == 0 ? 0.45 : 1.35) * Sum.median(theirs[e].all) || Sum.median(ours[e].first) > 0.85 * Sum.median(theirs[e].first)) { wrong++; System.out.println("  WRONG: slower than Telegram's own there, " + (e == 0 ? "engine" : "tgnet")); }
        System.out.println("nothing is cut, or connections die by themselves:");
        final Object[][] nets = {{"ordinary", 200.0, 120L, 0L}, {"far", 60.0, 900L, 0L}, {"EDGE", 15.0, 500L, 0L}, {"GPRS", 5.0, 900L, 0L}, {"2G, 12 kbit/s", 1.5, 1_200L, 0L}, {"they die after 3-9 s", 60.0, 200L, 6_000L}, {"EDGE, 4-12 s", 15.0, 500L, 8_000L}, {"GPRS, 10-30 s", 5.0, 900L, 20_000L}};
        for (Object[] n : nets) {
            final StringBuilder line = new StringBuilder(String.format("%22s |", n[0]));
            for (boolean engine : new boolean[] {true, false}) {
                final Sum sum = new Sum();
                for (int seed = 0; seed < seeds; seed++) {
                    final SimChats c = one(engine, seed, net((Double) n[1], (Long) n[2], (Long) n[3]), false);
                    sum.add(c);
                    if (c.allAt < 0) wrong(c, seed, (String) n[0], "they never come");
                    if (c.old > 0) wrong(c, seed, (String) n[0], "a page of the old list");
                    if ((Long) n[3] == 0 && (c.cancelled > 2 * c.lists || c.asked.size() > 5 + 5 * c.lists)) wrong(c, seed, (String) n[0], "not Telegram's pages");
                }
                line.append(sum).append(" |");
            }
            System.out.println(line);
        }
        System.out.println(wrong == 0 ? "OK" : wrong + " WRONG");
        System.exit(wrong == 0 ? 0 : 1);
    }
}
