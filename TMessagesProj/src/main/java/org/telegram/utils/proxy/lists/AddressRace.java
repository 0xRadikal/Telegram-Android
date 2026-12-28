package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One check of a proxy that has several addresses (SPEC §5.6): the first one, and while it is silent the next, and so on; the first
 * answer wins. A blocked address is silent for the whole time a check has, so one after the other would find a working one too late,
 * and all at once would open connections that are mostly not needed (as in Happy Eyeballs, RFC 8305).
 */
public final class AddressRace {
    /** The next address starts so long after the last one, if nobody has answered; sooner if one has failed. */
    public static final long NEXT_MS = 1_500;
    /** On a slow link: a second exchange would only slow down the first (REVIEW R189). */
    public static final long NEXT_SLOW_MS = 4_000;
    /** On a slow link the third address starts after 8 s and may need three (REVIEW R243). */
    private static final long LEAST_MS = 5_000;

    private final List<String> waiting = new ArrayList<>();
    private final Set<String> running = new LinkedHashSet<>();
    private final Set<String> known = new LinkedHashSet<>();
    private final long nextMs, limitMs, graceMs;
    private long endsAt;
    private boolean begun;
    private long lastStart = Long.MIN_VALUE / 2;
    private boolean moreToCome;

    /** As below, without a grace. */
    public AddressRace(List<String> order, boolean moreToCome, long nextMs, long limitMs, long now) {
        this(order, moreToCome, nextMs, limitMs, 0, now);
    }

    /**
     * @param limitMs the time the check has, from the first address on; DNS has as long before that
     * @param graceMs so much longer it waits for the addresses that run by then: one that has answered has further questions to answer
     *                (REVIEW R250), and one that is silent ends by itself
     * @param moreToCome DNS has not answered yet: without an address the race waits for it
     */
    public AddressRace(List<String> order, boolean moreToCome, long nextMs, long limitMs, long graceMs, long now) {
        this.nextMs = nextMs;
        this.limitMs = limitMs;
        this.graceMs = graceMs;
        this.endsAt = now + limitMs;
        this.moreToCome = moreToCome;
        add(order);
    }

    /** Addresses DNS has named meanwhile: those that are new go to the end. */
    public void add(List<String> addresses) {
        for (String a : addresses) if (known.add(a)) waiting.add(a);
    }

    /** DNS has said all it will. */
    public void noMore() {
        moreToCome = false;
    }

    /** The addresses to ask now, usually one or none. Each is given once. */
    public List<String> start(long now) {
        final List<String> out = new ArrayList<>(1);
        if (begun && now >= endsAt) waiting.clear(); // too late for them
        while (!waiting.isEmpty() && now < endsAt && (running.isEmpty() || now - lastStart >= nextMs)) {
            final String a = waiting.remove(0);
            running.add(a);
            out.add(a);
            lastStart = now;
            if (!begun) {
                begun = true;
                endsAt = now + limitMs;
            }
        }
        return out;
    }

    /** An address has failed (refused, or its own time was up): the next one need not wait. */
    public void failed(String address) {
        if (running.remove(address)) lastStart = Long.MIN_VALUE / 2;
    }

    /** Nobody answered, and nobody will. */
    public boolean isLost(long now) {
        return now >= endsAt + (running.isEmpty() ? 0 : graceMs) || running.isEmpty() && waiting.isEmpty() && !moreToCome;
    }

    /** How long an address that starts now may be silent: as long as the check has, but the last one has some time, too. */
    public long leftMs(long now) {
        return Math.max(LEAST_MS, endsAt - now);
    }

    /** When to look again, if nothing happens: the next start, or the end. */
    public long lookAgainAt() {
        return waiting.isEmpty() ? endsAt + (running.isEmpty() ? 0 : graceMs) : Math.min(endsAt, running.isEmpty() ? lastStart : lastStart + nextMs);
    }
}
