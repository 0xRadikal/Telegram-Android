package org.telegram.utils.proxy.lists;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * SPEC §5.6 (REVIEW R262): secure DNS, by whichever of its servers this network lets through. A blocked server may refuse at once or be silent
 * for as long as anybody waits. One after the other, each with its 4 s of patience, the fourth was asked after 13 s, when no check waited for
 * the answer any more, and secure DNS was taken for blocked: where the network's own DNS lies, no proxy with a name could be reached then.
 * <p>
 * So the next server is asked while the last is silent, and the first that answers is asked alone from then on. Many names are asked for at once
 * (a list of a hundred proxies has seventy): only one question at a time looks for a server, and the others wait for what it finds.
 * <p>
 * Each server that is asked costs some 6 KB. On 12 kbit/s none answers in time, every search asked all six, one search followed the other, and Telegram
 * and the checks had a fifth of the line less (REVIEW R272, emulator run 52513893785: 133 connections in nine minutes). So when nobody has answered there is
 * a pause, longer each time; and where the line is known to be slow, the next server waits longer for its turn.
 */
public final class SecureServers {

    public interface Asker {
        /** One server and one name, on the caller's thread. @return the addresses; empty: there is no such name; null: no answer, after some seconds at most */
        List<String> ask(String server, String host);
    }

    /** Nobody was asked: the question had waited for too long. */
    public static final List<String> NOT_ASKED = new ArrayList<>(0);

    private final Asker asker;
    private final Executor executor;
    private final long pauseMs;
    /** The pause doubles so often, at most. */
    private static final int DOUBLED = 4;
    /** Whoever holds it looks for a server. */
    private final Object search = new Object();
    private volatile String found;
    private volatile long inVainAt; // nanoTime, when the last search had ended; 0: it had found one
    private volatile int vain; // searches in a row

    /** @param pauseMs after a search that has found nobody the next one waits for so long, then for twice as long, and so on */
    public SecureServers(Asker asker, Executor executor, long pauseMs) {
        this.asker = asker;
        this.executor = executor;
        this.pauseMs = pauseMs;
    }

    /** Another network, or other servers: what was found says nothing any more. */
    public void forget() {
        found = null;
        inVainAt = 0;
        vain = 0;
    }

    private boolean isPause() {
        final long at = inVainAt;
        return at != 0 && System.nanoTime() - at < (pauseMs * 1_000_000 << Math.min(Math.max(vain, 1) - 1, DOUBLED));
    }

    /**
     * On a thread of the caller's own.
     * @param withinMs nobody waits for the answer after so long
     * @param nextMs   so long a server may be silent before the next is asked as well
     * @return the addresses; empty: there is no such name; {@link #NOT_ASKED}; null: no server answers
     */
    public List<String> ask(String host, String[] servers, long withinMs, long nextMs) {
        final long begun = System.nanoTime(), until = begun + withinMs * 1_000_000;
        if (withinMs <= 0 || isPause()) return NOT_ASKED;
        final String known = found;
        if (known != null && Arrays.asList(servers).contains(known)) {
            final List<String> ips = asker.ask(known, host);
            if (ips != null) return ips;
        }
        synchronized (search) {
            final String other = found; // somebody has looked meanwhile
            if (other != null && !other.equals(known) && Arrays.asList(servers).contains(other)) {
                if (System.nanoTime() - until >= 0) return NOT_ASKED;
                final List<String> ips = asker.ask(other, host);
                if (ips != null) return ips;
            } else if (inVainAt != 0 && inVainAt - begun >= 0) {
                return null;
            }
            if (System.nanoTime() - until >= 0) return NOT_ASKED;
            final List<String> ips = search(host, servers, known, until, nextMs);
            vain = ips == null ? vain + 1 : 0;
            inVainAt = ips == null ? System.nanoTime() | 1 : 0;
            return ips;
        }
    }

    private static final class Answer {
        final String server;
        final List<String> ips;

        Answer(String server, List<String> ips) {
            this.server = server;
            this.ips = ips;
        }
    }

    /** @param last has just been silent: it comes after the others */
    private List<String> search(final String host, String[] servers, String last, long until, long nextMs) {
        final List<String> order = new ArrayList<>(servers.length);
        Collections.addAll(order, servers);
        if (last != null && order.remove(last)) order.add(last);
        final CompletionService<Answer> race = new ExecutorCompletionService<>(executor);
        final List<Future<Answer>> asked = new ArrayList<>();
        try {
            for (int left = 0; left > 0 || !order.isEmpty(); ) {
                final long wait = (until - System.nanoTime()) / 1_000_000;
                if (wait <= 0) return null;
                if (!order.isEmpty()) {
                    final String server = order.remove(0);
                    asked.add(race.submit(new Callable<Answer>() {
                        @Override
                        public Answer call() {
                            return new Answer(server, asker.ask(server, host));
                        }
                    }));
                    left++;
                }
                final Future<Answer> done = race.poll(order.isEmpty() ? wait : Math.min(wait, nextMs), TimeUnit.MILLISECONDS);
                if (done == null) continue;
                left--;
                final Answer a = done.get();
                if (a.ips != null) {
                    found = a.server;
                    return a.ips;
                }
            }
            return null;
        } catch (ExecutionException e) {
            return null; // an asker does not throw
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            for (Future<Answer> f : asked) f.cancel(false);
        }
    }
}
