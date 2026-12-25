package org.telegram.messenger;
import java.util.PriorityQueue;
public class AndroidUtilities {
    public static long now;
    /** While a DispatchQueue's task runs: the time it has taken so far. What it posts comes after that. */
    public static long taskTookMs;
    private static long seq;
    private static final class Task { final long at, n; final Runnable r; Task(long at, long n, Runnable r) { this.at = at; this.n = n; this.r = r; } }
    private static final PriorityQueue<Task> q = new PriorityQueue<>((a, b) -> a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.n, b.n));
    public static void runOnUIThread(Runnable r) { runOnUIThread(r, 0); }
    public static void runOnUIThread(Runnable r, long delay) { q.add(new Task(now + taskTookMs + delay, seq++, r)); }
    public static void cancelRunOnUIThread(Runnable r) { q.removeIf(t -> t.r == r); }
    public static int pending() { return q.size(); }
    /** From the start again (chats/SimChats runs thousands in one process; the scenarios have one each). */
    public static void reset() { q.clear(); now = taskTookMs = 0; }
    /** The clocks of fuzz.sh, for a download's thread as well: they go with the simulated one. */
    public static long nanos() { return (now + taskTookMs) * 1_000_000L; }
    public static void sleep(long ms) throws InterruptedException { taskTookMs += ms; }
    public static long wall() { return 1_798_000_000_000L + now; }
    public static void advance(long ms) { long end = now + ms; while (!q.isEmpty() && q.peek().at <= end) { Task t = q.poll(); now = Math.max(now, t.at); t.r.run(); } now = end; }
}
