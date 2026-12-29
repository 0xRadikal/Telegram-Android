package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SPEC §5.4: which proxy checks run, and when. Pure bookkeeping; the app starts the real checks
 * (ConnectionsManager.checkProxy) for the ids that {@link #dispatch} returns and reports back with {@link #finished}.
 * <ul>
 *   <li>Priorities: failover first, then the user's own "Check Now", then rows the user can see, then background sweeps.
 *   Inside a priority FIFO, but for what the screens ask for: the list in front of the user goes first
 *   ({@link #setInFront}), of the rows those that came on screen last ({@link #shown}), and proxies known to be dead last
 *   ({@link #known}). And where failover's best candidates are dead and it asks for all others, "Check Now" goes before
 *   those ({@link #longTail}).</li>
 *   <li>At most 4 checks at once ({@link #MAX_IN_FLIGHT}: tgnet runs 4 proxy connections and queues the rest itself),
 *   or 8 with tgnet's MTProto engine ({@link #MAX_IN_FLIGHT_ENGINE}), where every check is its own session. With the
 *   engine, failover and Check Now may use up to {@link #URGENT_EXTRA_ENGINE} more, so they never wait for background
 *   checks to end (round 15). On a link that has just been quick, so may the rows on screen (REVIEW R208).</li>
 *   <li>Fewer at once on a link that cannot carry them ({@link CheckPace}, REVIEW R189); the urgent extra shrinks with
 *   it. More on a link that has just been quick: there a check that has been silent for {@link #HOLDS_UP_MS} holds up nobody
 *   (REVIEW R252).</li>
 *   <li>WEB proxies: one at a time, and after every other proxy of the same priority (§5.4: lowest priority).</li>
 *   <li>A result is reused while it is young enough for whoever asks: 2 minutes for failover ({@link #FRESH_MS}), 15
 *   minutes for the proxy screens ({@link #STALE_MS}, round 12), never when the user asked.</li>
 * </ul>
 * Not thread-safe: the app uses it on one thread (the UI thread).
 */
public final class CheckQueue {

    /** USER: the user's "Check Now" on one proxy or a selection (round 15). Test All is a SWEEP: a list's worth. */
    public enum Priority { FAILOVER, USER, VISIBLE, SWEEP }

    /** tgnet without the engine: Defines.h PROXY_CONNECTIONS_COUNT. More would wait in tgnet's own queue, ahead of failover. */
    public static final int MAX_IN_FLIGHT = 4;
    /**
     * tgnet's MTProto engine: each check is a new session with no native slot (ConnectionsManagerEngine.cpp
     * engineCheckProxy), so a whole failover batch (8, {@link ProxyHealth#failoverBatches}) runs at once.
     */
    public static final int MAX_IN_FLIGHT_ENGINE = 8;
    /**
     * Round 15: with the engine, failover and Check Now may run this many checks beyond {@link #MAX_IN_FLIGHT_ENGINE}.
     * A dead proxy holds its check for the engine's whole 10 s; with eight of them running (a list full of dead
     * proxies being swept), a Check Now waited about 7 s to start a check of half a second (emulator run 49443227539),
     * and failover waited the same. Without the engine there is none: more checks would only wait in tgnet's own queue.
     */
    public static final int URGENT_EXTRA_ENGINE = 4;
    /**
     * REVIEW R252 (the owner, in Iran: "it has been testing 300 proxies for nine minutes"): four of five were dead, and each held one of
     * eight places for 10 s, twice. On a link that answers within {@link CheckPace#QUICK_MS} a check that has been silent for longer
     * than this waits for a dead proxy, or nearly so. All it costs is a packet now and then: it no longer counts, up to so many of them.
     * Not that of a proxy that worked the last time: then the link may have become slow, and more checks would only make it slower.
     */
    public static final long HOLDS_UP_MS = 2_000;
    public static final int MAX_SILENT = 16;
    /** Failover and "Switch to the fastest" decide on results younger than this. */
    public static final long FRESH_MS = 2 * 60_000L;
    /**
     * Round 12: the proxy screens check a proxy again only when its result is older than this. Before, they did after
     * 2 minutes, so leaving the screen and coming back checked a whole list again (the owner: "it tests all 100 again").
     */
    public static final long STALE_MS = 15 * 60_000L;

    private static final class Item {
        final String id;
        final boolean web;
        final boolean heavy;
        Priority priority;
        boolean byUser; // "Check Now", whoever else has asked for it as well
        long shownAt;

        Item(String id, boolean web, boolean heavy, Priority priority) {
            this.id = id;
            this.web = web;
            this.heavy = heavy;
            this.priority = priority;
        }
    }

    private final int maxInFlight;
    private final int urgentExtra;
    private final CheckPace pace;
    private final Map<String, Item> queued = new LinkedHashMap<>();
    private final Set<String> inFlight = new HashSet<>();
    private final Map<String, Long> startedAt = new HashMap<>();
    private final Set<String> heavyInFlight = new HashSet<>();
    private final Map<String, Priority> runningPriority = new HashMap<>();
    private final Set<String> webInFlight = new HashSet<>();
    private final Set<String> worked = new HashSet<>();
    private final Set<String> dead = new HashSet<>();
    private Set<String> inFront = new HashSet<>();
    /** By then every check has ended, at the engine's 10 s and a little more, but for a WEB proxy's. */
    private static final long LONGEST_MS = 12_000;
    /** Rows that come on screen within this time do so together: a screenful is drawn at once, a list flung row by row. */
    private static final long TOGETHER_MS = 100;
    private long shownAt;
    private long lastShownAt = Long.MIN_VALUE / 4;

    public CheckQueue() {
        this(MAX_IN_FLIGHT);
    }

    /** @param maxInFlight checks at once: {@link #MAX_IN_FLIGHT}, or {@link #MAX_IN_FLIGHT_ENGINE} with the engine */
    public CheckQueue(int maxInFlight) {
        this(maxInFlight, 0);
    }

    /**
     * @param urgentExtra how many more checks failover and Check Now may run beyond maxInFlight, and on a quick link the
     *                    rows on screen: 0, or {@link #URGENT_EXTRA_ENGINE} with the engine
     */
    public CheckQueue(int maxInFlight, int urgentExtra) {
        this(maxInFlight, urgentExtra, null);
    }

    /** @param pace lowers the number at once on a slow link (with the engine), or null: always maxInFlight */
    public CheckQueue(int maxInFlight, int urgentExtra, CheckPace pace) {
        if (maxInFlight < 1) throw new IllegalArgumentException("maxInFlight < 1");
        if (urgentExtra < 0) throw new IllegalArgumentException("urgentExtra < 0");
        this.maxInFlight = maxInFlight;
        this.urgentExtra = urgentExtra;
        this.pace = pace;
    }

    public int urgentExtra() { return urgentExtra; }

    public int maxInFlight() { return maxInFlight; }

    /**
     * Asks for a check.
     * @param lastCheckAt wall-clock time of the last finished check, 0 if none
     * @param force       the user asked for it ("Test all"): a fresh result is not reused
     * @return true if the proxy is queued (or already queued / running); false if a fresh result is reused
     */
    public boolean request(String id, boolean web, Priority priority, long now, long lastCheckAt, boolean force) {
        return request(id, web, priority, now, lastCheckAt, force ? 0 : FRESH_MS);
    }

    /**
     * Asks for a check unless the last one is younger than maxAgeMs.
     * @param maxAgeMs how old a result may be and still be reused; 0 or less: always check (the user asked)
     * @return true if the proxy is queued (or already queued / running); false if a young enough result is reused
     */
    public boolean request(String id, boolean web, Priority priority, long now, long lastCheckAt, long maxAgeMs) {
        return request(id, web, false, priority, now, lastCheckAt, maxAgeMs);
    }

    /** @param heavy a fake-TLS proxy: its check moves three times the bytes of a plain one ({@link CheckPace#HEAVY}) */
    public boolean request(String id, boolean web, boolean heavy, Priority priority, long now, long lastCheckAt, long maxAgeMs) {
        if (inFlight.contains(id)) {
            // The screen's sweep starts the first checks before the rows on screen have asked (REVIEW R197).
            if (priority.ordinal() < runningPriority.get(id).ordinal()) runningPriority.put(id, priority);
            return true;
        }
        Item existing = queued.get(id);
        if (existing != null) {
            if (priority.ordinal() < existing.priority.ordinal()) existing.priority = priority;
            existing.byUser |= priority == Priority.USER;
            return true;
        }
        if (maxAgeMs > 0 && isFresh(now, lastCheckAt, maxAgeMs)) return false;
        final Item item = new Item(id, web, heavy, priority);
        item.byUser = priority == Priority.USER;
        queued.put(id, item);
        return true;
    }

    /** A check counts as fresh for 2 minutes; a time in the future (clock moved back) is not fresh. */
    public static boolean isFresh(long now, long lastCheckAt) {
        return isFresh(now, lastCheckAt, FRESH_MS);
    }

    /** Whether a check at lastCheckAt is younger than maxAgeMs at now; a time in the future is not. */
    public static boolean isFresh(long now, long lastCheckAt, long maxAgeMs) {
        return lastCheckAt > 0 && now >= lastCheckAt && now - lastCheckAt < maxAgeMs;
    }

    /** The ids to start now, best first. They count as in flight until {@link #finished}. */
    public List<String> dispatch() {
        return dispatch(0);
    }

    /** @param now a monotonic clock in ms, the one {@link #finished(String, long, boolean)} gets */
    public List<String> dispatch(long now) {
        List<String> start = new ArrayList<>();
        while (true) {
            final boolean longTail = longTail();
            Item next = null;
            for (Item item : queued.values()) {
                if (item.web && !webInFlight.isEmpty()) continue;           // WEB: one at a time
                if (next == null || better(item, next, longTail)) next = item;
            }
            if (next == null) break;
            final boolean urgent = next.priority == Priority.FAILOVER || next.priority == Priority.USER;
            if (!mayStart(next, urgent, now)) break;
            queued.remove(next.id);
            inFlight.add(next.id);
            startedAt.put(next.id, now);
            runningPriority.put(next.id, next.priority);
            if (next.web) webInFlight.add(next.id);
            if (next.heavy) heavyInFlight.add(next.id);
            start.add(next.id);
        }
        return start;
    }

    /**
     * Failover goes first with its best candidates, eight at a time. If these are dead, it asks for all others, by the dozen.
     * What the user asks for goes before those (REVIEW R214): in a list with ninety-nine dead ones a "Check Now" was
     * answered after 88 s.
     */
    private boolean longTail() {
        int n = 0;
        for (Item item : queued.values()) if (item.priority == Priority.FAILOVER) n++;
        return n > Limits.FAILOVER_TOP_N;
    }

    private boolean mayStart(Item next, boolean urgent, long now) {
        int places = maxInFlight;
        if (urgent) {
            places += urgentExtra + Math.max(0, inFlight.size() - urgentInFlight() - maxInFlight); // theirs alone, whatever the rows have
        } else if (next.priority == Priority.VISIBLE && atRest(now) && pace != null && pace.isQuick(now)) {
            // Rows on screen do not wait for dead proxies nobody sees, each of which holds its place for 10 s (REVIEW R208).
            // Not while the list is flung: the rows that fly past would take the places.
            places += urgentExtra;
        }
        if (inFlight.size() - silent(now) >= places) return false;
        if (pace == null || pace.limit() >= maxInFlight) return true;
        final int limit = pace.limit() + (urgent ? urgentExtra * pace.limit() / maxInFlight : 0);
        return load(now) + (next.heavy ? CheckPace.HEAVY : 1) <= limit; // HEAVY fits into CheckPace.MIN: each gets its turn
    }

    /** The running checks that hold up nobody ({@link #HOLDS_UP_MS}). */
    private int silent(long now) {
        if (pace == null || !pace.staysQuick(now)) return 0;
        int n = 0;
        for (Map.Entry<String, Long> e : startedAt.entrySet()) if (now - e.getValue() >= HOLDS_UP_MS && !worked.contains(e.getKey())) n++;
        return Math.min(n, MAX_SILENT);
    }

    private int urgentInFlight() {
        int n = 0;
        for (Priority p : runningPriority.values()) if (p == Priority.FAILOVER || p == Priority.USER) n++;
        return n;
    }

    /** No row has come on screen for a moment: the user looks at those that are there. */
    private boolean atRest(long now) {
        return now - lastShownAt >= TOGETHER_MS;
    }

    /**
     * What the running checks weigh at a reduced pace: not a plain one that has been silent for too long, and no WEB proxy's
     * for longer than others can take ({@link #LONGEST_MS}): it may run for 30 s, and held up a queue of 58 (REVIEW R218).
     */
    private int load(long now) {
        final long patience = patienceMs();
        int n = 0;
        for (Map.Entry<String, Long> e : startedAt.entrySet()) {
            if (heavyInFlight.contains(e.getKey())) n += CheckPace.HEAVY;
            else if (now - e.getValue() < patience) n++;
        }
        return n;
    }

    private long patienceMs() {
        return Math.min(pace.patienceMs(), LONGEST_MS);
    }

    /**
     * {@link #dispatch} has room in this many ms, though nothing ended: the list on screen has come to rest, or, at a
     * reduced pace, a running check stops counting. -1: nothing to wait for.
     */
    public long nextLookMs(long now) {
        if (pace == null || queued.isEmpty()) return -1;
        if (!atRest(now)) return lastShownAt + TOGETHER_MS - now;
        final boolean full = pace.limit() >= maxInFlight;
        if (full && !pace.staysQuick(now)) return -1;
        final long patience = full ? HOLDS_UP_MS : patienceMs();
        long next = -1;
        for (Map.Entry<String, Long> e : startedAt.entrySet()) {
            final long left = (full ? worked : heavyInFlight).contains(e.getKey()) ? 0 : e.getValue() + patience - now;
            if (left > 0 && (next < 0 || left < next)) next = left;
        }
        return next;
    }

    /**
     * The proxies of the list in front of the user (REVIEW R203): of what the screens ask for, they go first. A sweep asks
     * for every list, in one order: with a hundred dead proxies in another list, those of the one the user looked at had
     * their turn after two minutes.
     */
    public void setInFront(Set<String> ids) {
        inFront = new HashSet<>(ids);
    }

    public Set<String> inFront() {
        return inFront;
    }

    public boolean isInFront(String id) {
        return inFront.contains(id);
    }

    /**
     * What the proxy's last check says, when it is asked for; not for a second try, whose first one is no verdict yet.
     * Of what the screens ask for, those known to be dead go after all others (REVIEW R205), and also after the others' second
     * tries (REVIEW R210): on a slow link these came behind forty dead ones, whose silence had just been taken for a sign that
     * it is not our own load, and at full speed again they failed as well.
     */
    public void known(String id, boolean hasWorked, boolean isDead) {
        if (hasWorked) worked.add(id); else worked.remove(id);
        if (isDead) dead.add(id); else dead.remove(id);
    }

    /**
     * The proxy's row has come on screen, and it was asked for as {@link Priority#VISIBLE}. The rows that came last go
     * first (REVIEW R204): in request order, those the user had scrolled to waited behind all that had passed by, for as
     * long as if there were no priorities (138 s at the end of a hundred, most of them dead).
     * @param now a monotonic clock in ms
     */
    public void shown(String id, long now) {
        if (now - shownAt >= TOGETHER_MS) shownAt = now;
        lastShownAt = now;
        final Item item = queued.get(id);
        if (item != null) item.shownAt = shownAt;
    }

    /**
     * Higher priority first. Inside what the screens ask for: the list in front of the user first, then the rows that came
     * on screen last, then those not known to be dead. Then non-WEB before WEB; otherwise keep request order.
     */
    private boolean better(Item a, Item b, boolean longTail) {
        if (longTail && a.byUser != b.byUser) return a.byUser;
        if (a.priority != b.priority) return a.priority.ordinal() < b.priority.ordinal();
        if (a.priority == Priority.VISIBLE || a.priority == Priority.SWEEP) {
            final boolean front = isInFront(a.id);
            if (front != isInFront(b.id)) return front;
            if (a.shownAt != b.shownAt) return a.shownAt > b.shownAt;
            if (dead.contains(a.id) != dead.contains(b.id)) return !dead.contains(a.id);
        }
        return !a.web && b.web;
    }

    /** The check ended, or never ran: nothing is learned about the link. */
    public void finished(String id) {
        inFlight.remove(id);
        startedAt.remove(id);
        heavyInFlight.remove(id);
        webInFlight.remove(id);
        runningPriority.remove(id);
    }

    /**
     * The exchange that has answered began only at this time ({@link AddressRace}): until then the check waited for DNS, or for
     * another address of the same proxy, a blocked one. That says nothing about the link.
     */
    public void beganAt(String id, long at) {
        final Long before = startedAt.get(id);
        if (before != null && at > before) startedAt.put(id, at);
    }

    /** The check ended with this result (the pace learns from it; WEB checks are slow by nature and teach nothing). */
    public void finished(String id, long now, boolean answered) {
        final Long at = startedAt.get(id);
        final boolean hadWorked = worked.remove(id); // so that a second silence is no news
        if (answered) {
            worked.add(id);
            dead.remove(id);
        }
        if (pace != null && at != null && !webInFlight.contains(id)) pace.finished(at, now, answered, heavyInFlight.contains(id), hadWorked);
        finished(id);
    }

    /**
     * The highest priority a running check has been asked for with, or null. It says how the check's failure is judged
     * (round 12: failover's apart) and how soon its second try goes (REVIEW R197: behind a hundred rows nobody saw).
     */
    public Priority runningPriority(String id) {
        return runningPriority.get(id);
    }

    /** Drops queued (not running) requests of one priority, e.g. visible rows when the screen closes. */
    public void cancel(Priority priority) {
        for (Iterator<Item> it = queued.values().iterator(); it.hasNext(); ) {
            if (it.next().priority == priority) it.remove();
        }
    }

    /**
     * Drops the queued requests of one priority but those of {@code kept} (REVIEW R258: the user has left the list, and only the one that
     * is open is tested by itself).
     * @return the ids that were dropped
     */
    public List<String> cancelAllBut(Priority priority, Set<String> kept) {
        final List<String> dropped = new ArrayList<>();
        for (Iterator<Item> it = queued.values().iterator(); it.hasNext(); ) {
            final Item item = it.next();
            if (item.priority == priority && !kept.contains(item.id)) {
                it.remove();
                dropped.add(item.id);
            }
        }
        return dropped;
    }

    /** Drops the request for one proxy, if it has not started: the proxy is gone. */
    public void drop(String id) {
        queued.remove(id);
    }

    /**
     * Who asked with this priority needs the answers no longer, as auto-switch when it has decided (REVIEW R213). Its requests
     * that have not started fall back to what others have asked for them with, or are dropped.
     * @param others id to the highest priority anybody else has asked with
     * @return the ids that have fallen back
     */
    public List<String> release(Priority priority, Map<String, Priority> others) {
        final List<String> kept = new ArrayList<>();
        for (Iterator<Item> it = queued.values().iterator(); it.hasNext(); ) {
            final Item item = it.next();
            if (item.priority != priority) continue;
            final Priority other = others.get(item.id);
            if (other == null) {
                it.remove();
            } else {
                item.priority = other;
                kept.add(item.id);
            }
        }
        return kept;
    }

    public boolean isQueued(String id) { return queued.containsKey(id); }

    public boolean isRunning(String id) { return inFlight.contains(id); }

    public int queuedCount() { return queued.size(); }

    public int runningCount() { return inFlight.size(); }
}
