package org.telegram.messenger;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestTimeDelegate;
import org.telegram.utils.proxy.ProxySettings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
/**
 * A slow link that every running check shares equally (REVIEW R189, R190), as GPRS does: a check needs workMs of the whole
 * link, and answers latencyMs after its bytes are through; with n at once each gets an nth of it. The engine gives it 10 s.
 * Proxies in dead never answer, and use nothing. Some need more of the link (a fake-TLS proxy: work).
 */
final class SharedLink implements ConnectionsManager.Link {
    private static final class Check { double work, left; long at, askedAt = -1; RequestTimeDelegate d; boolean dead; }
    private static final long STEP = 50, RESTART = 5_000;
    private final double workMs; private final long latencyMs;
    final Set<String> dead = new HashSet<>();
    final Map<String, Double> work = new HashMap<>();
    private final List<Check> running = new ArrayList<>();
    int most;
    SharedLink(double workMs, long latencyMs) { this.workMs = workMs; this.latencyMs = latencyMs; }
    @Override public void check(ProxySettings s, RequestTimeDelegate d) {
        final Check c = new Check();
        c.left = c.work = work.containsKey(s.getAddress()) ? work.get(s.getAddress()) : workMs; c.at = AndroidUtilities.now; c.d = d; c.dead = dead.contains(s.getAddress());
        running.add(c);
        most = Math.max(most, running.size());
        if (running.size() == 1) AndroidUtilities.runOnUIThread(this::step, STEP);
    }
    private void step() {
        int live = 0;
        for (Check c : running) if (!c.dead && c.left > 0) live++;
        final List<Check> now = new ArrayList<>(running);
        for (Check c : now) {
            if (!c.dead && c.left > 0) {
                c.left -= (double) STEP / live;
                // The engine asks once connected (half of latencyMs), a fake-TLS proxy after its hello too (two thirds of
                // the work); with no answer in 5 s it opens a new connection and starts over (emulator run 50910221353).
                if (c.askedAt < 0 && AndroidUtilities.now - c.at >= latencyMs / 2 && (c.work <= workMs || c.left <= c.work / 3)) c.askedAt = AndroidUtilities.now;
                if (c.askedAt >= 0 && AndroidUtilities.now - c.askedAt >= RESTART) { c.left = c.work; c.askedAt = -1; }
                if (c.left <= 0) { // through: the answer comes a round trip later, if the engine still waits
                    final long due = latencyMs;
                    AndroidUtilities.runOnUIThread(() -> { if (running.remove(c)) c.d.run(AndroidUtilities.now - c.at); }, due);
                }
            }
            if (AndroidUtilities.now - c.at >= 10_000 && running.remove(c)) c.d.run(-1);
        }
        if (!running.isEmpty()) AndroidUtilities.runOnUIThread(this::step, STEP);
    }
}
