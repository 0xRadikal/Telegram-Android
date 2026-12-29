package org.telegram.messenger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
/**
 * Stub. Most scenarios drop the queue's tasks (no list is downloaded). A scenario that serves downloads (SimHttp)
 * sets run: the tasks then run on the simulated clock, as soon as it moves, or after the queue's delay (a slow
 * download: REVIEW R187). As on the real one, a thread, one task runs after the other: the next waits for the time this one
 * takes (SimHttp.slowMs), and so does what it posts to the UI. Every task posted is noted with the queue's name (REVIEW R184:
 * what the user waits for has its own queue).
 */
public class DispatchQueue extends Thread {
    public static boolean run;
    public static final List<String> posted = new ArrayList<>();
    public static final Map<String, Long> delayMs = new HashMap<>();
    private final String name;
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private boolean busy;
    public DispatchQueue(final String threadName) { name = threadName; }
    public boolean postRunnable(Runnable runnable) {
        posted.add(name);
        if (run) {
            tasks.add(runnable);
            if (!busy) next();
        }
        return true;
    }
    public void recycle() { }
    private void next() {
        final Runnable task = tasks.poll();
        busy = task != null;
        if (!busy) return;
        final Long delay = delayMs.get(name);
        AndroidUtilities.runOnUIThread(() -> {
            AndroidUtilities.taskTookMs = 0;
            task.run();
            final long took = AndroidUtilities.taskTookMs;
            AndroidUtilities.taskTookMs = 0;
            AndroidUtilities.runOnUIThread(this::next, took);
        }, delay == null ? 0 : delay);
    }
}
