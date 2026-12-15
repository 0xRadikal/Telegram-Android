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
 *   FIFO inside a priority.</li>
 *   <li>At most 4 checks at once ({@link #MAX_IN_FLIGHT}: tgnet runs 4 proxy connections and queues the rest itself),
 *   or 8 with tgnet's MTProto engine ({@link #MAX_IN_FLIGHT_ENGINE}), where every check is its own session. With the
 *   engine, failover and Check Now may use up to {@link #URGENT_EXTRA_ENGINE} more, so they never wait for background
 *   checks to end (round 15).</li>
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
        Priority priority;

        Item(String id, boolean web, Priority priority) {
            this.id = id;
            this.web = web;
            this.priority = priority;
        }
    }

    private final int maxInFlight;
    private final int urgentExtra;
    private final Map<String, Item> queued = new LinkedHashMap<>();
    private final Set<String> inFlight = new HashSet<>();
    private final Map<String, Priority> runningPriority = new HashMap<>();
    private final Set<String> webInFlight = new HashSet<>();

    public CheckQueue() {
        this(MAX_IN_FLIGHT);
    }

    /** @param maxInFlight checks at once: {@link #MAX_IN_FLIGHT}, or {@link #MAX_IN_FLIGHT_ENGINE} with the engine */
    public CheckQueue(int maxInFlight) {
        this(maxInFlight, 0);
    }

    /**
     * @param urgentExtra how many more checks failover and Check Now may run beyond maxInFlight: 0, or
     *                    {@link #URGENT_EXTRA_ENGINE} with the engine
     */
    public CheckQueue(int maxInFlight, int urgentExtra) {
        if (maxInFlight < 1) throw new IllegalArgumentException("maxInFlight < 1");
        if (urgentExtra < 0) throw new IllegalArgumentException("urgentExtra < 0");
        this.maxInFlight = maxInFlight;
        this.urgentExtra = urgentExtra;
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
        if (inFlight.contains(id)) return true;
        Item existing = queued.get(id);
        if (existing != null) {
            if (priority.ordinal() < existing.priority.ordinal()) existing.priority = priority;
            return true;
        }
        if (maxAgeMs > 0 && isFresh(now, lastCheckAt, maxAgeMs)) return false;
        queued.put(id, new Item(id, web, priority));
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
        List<String> start = new ArrayList<>();
        while (true) {
            Item next = null;
            for (Item item : queued.values()) {
                if (item.web && !webInFlight.isEmpty()) continue;           // WEB: one at a time
                if (next == null || better(item, next)) next = item;
            }
            if (next == null) break;
            final boolean urgent = next.priority == Priority.FAILOVER || next.priority == Priority.USER;
            if (inFlight.size() >= maxInFlight + (urgent ? urgentExtra : 0)) break; // the extra is theirs alone
            queued.remove(next.id);
            inFlight.add(next.id);
            runningPriority.put(next.id, next.priority);
            if (next.web) webInFlight.add(next.id);
            start.add(next.id);
        }
        return start;
    }

    /** Higher priority first; inside a priority non-WEB before WEB; otherwise keep request order. */
    private static boolean better(Item a, Item b) {
        if (a.priority != b.priority) return a.priority.ordinal() < b.priority.ordinal();
        return !a.web && b.web;
    }

    public void finished(String id) {
        inFlight.remove(id);
        webInFlight.remove(id);
        runningPriority.remove(id);
    }

    /** The priority a running check was started with (round 12: failover results are judged apart), or null. */
    public Priority runningPriority(String id) {
        return runningPriority.get(id);
    }

    /** Drops queued (not running) requests of one priority, e.g. visible rows when the screen closes. */
    public void cancel(Priority priority) {
        for (Iterator<Item> it = queued.values().iterator(); it.hasNext(); ) {
            if (it.next().priority == priority) it.remove();
        }
    }

    public boolean isQueued(String id) { return queued.containsKey(id); }

    public boolean isRunning(String id) { return inFlight.contains(id); }

    public int queuedCount() { return queued.size(); }

    public int runningCount() { return inFlight.size(); }
}
