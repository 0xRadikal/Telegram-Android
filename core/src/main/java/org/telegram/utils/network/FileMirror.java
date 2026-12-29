package org.telegram.utils.network;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A small file that several hosts have, and that is needed now, where some of them are blocked: a blocked host may refuse at once, or be
 * silent for minutes. The next one is asked while the last is silent, and the copy that came last is kept, for as long as the file may be
 * kept and, if no host answers, for longer.
 */
public final class FileMirror {

    public interface Source {
        /** @return the file from this host; null, or an exception: it has none. Not longer than the time limit, please. */
        byte[] get(String host) throws Exception;
    }

    private final String[] hosts;
    private final Source source;
    private final File copy, note;
    private final long keepMs, nextMs, limitMs;
    private final ThreadPoolExecutor threads;
    private String best; // the host that answered last

    /**
     * @param copy    where the file is kept; next to it, a note of its version
     * @param keepMs  for so long no host is asked again
     * @param nextMs  the next host is asked when the last has been silent for so long
     * @param limitMs an answer comes within this time, or none does
     */
    public FileMirror(String[] hosts, Source source, File copy, long keepMs, long nextMs, long limitMs) {
        this.hosts = hosts.clone();
        this.source = source;
        this.copy = copy;
        this.note = new File(copy.getPath() + ".version");
        this.keepMs = keepMs;
        this.nextMs = nextMs;
        this.limitMs = limitMs;
        threads = new ThreadPoolExecutor(hosts.length, hosts.length, 5, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
        threads.allowCoreThreadTimeOut(true);
    }

    /**
     * @param version who asks knows that there is this one (0: does not know): a copy that is older is good only if no host answers
     * @param now     wall-clock ms
     * @return null: no host answers, and there never was a copy. Takes its time; whoever asks meanwhile gets the same answer.
     */
    public synchronized byte[] get(int version, long now) {
        final long age = now - copy.lastModified();
        if (copy.length() > 0 && age >= 0 && age < keepMs && version <= read(note)) {
            final byte[] kept = bytes(copy);
            if (kept != null) return kept;
        }
        final byte[] file = ask();
        if (file == null) return bytes(copy);
        if (write(copy, file)) {
            copy.setLastModified(now);
            write(note, String.valueOf(Math.max(version, read(note))).getBytes());
        }
        return file;
    }

    private byte[] ask() {
        final List<String> order = new ArrayList<>();
        Collections.addAll(order, hosts);
        if (best != null && order.remove(best)) order.add(0, best);
        final CompletionService<Answer> race = new ExecutorCompletionService<>(threads);
        final long until = System.nanoTime() + limitMs * 1_000_000;
        final List<Future<Answer>> asked = new ArrayList<>();
        try {
            int left = 0;
            while (left > 0 || !order.isEmpty()) {
                final long wait = (until - System.nanoTime()) / 1_000_000;
                if (wait <= 0) return null;
                if (!order.isEmpty()) {
                    final String host = order.remove(0);
                    asked.add(race.submit(() -> new Answer(host, source.get(host))));
                    left++;
                }
                final Future<Answer> done = race.poll(order.isEmpty() ? wait : Math.min(wait, nextMs), TimeUnit.MILLISECONDS);
                if (done == null) continue;
                left--;
                try {
                    final Answer a = done.get();
                    if (a.file != null && a.file.length > 0) {
                        best = a.host;
                        return a.file;
                    }
                } catch (ExecutionException e) {
                    // this one has none: the next is asked at once
                }
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            for (Future<Answer> f : asked) f.cancel(true);
        }
    }

    private static final class Answer {
        final String host;
        final byte[] file;

        Answer(String host, byte[] file) {
            this.host = host;
            this.file = file;
        }
    }

    private static int read(File note) {
        final byte[] b = bytes(note);
        try {
            return b == null ? 0 : Integer.parseInt(new String(b).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static byte[] bytes(File f) {
        final int n = (int) f.length();
        if (n <= 0) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            final byte[] b = new byte[n];
            int have = 0;
            for (int k; have < n && (k = in.read(b, have, n - have)) > 0; ) have += k;
            return have == n ? b : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Whole, or not at all: the app may end at any moment. */
    private static boolean write(File f, byte[] b) {
        final File part = new File(f.getPath() + ".part");
        try {
            final File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(b);
            }
            if (part.renameTo(f)) return true;
        } catch (Exception e) {
            // no room: it is asked for again the next time
        }
        part.delete();
        return false;
    }
}
