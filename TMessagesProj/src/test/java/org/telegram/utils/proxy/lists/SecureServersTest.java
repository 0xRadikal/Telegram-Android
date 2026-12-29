package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SecureServersTest {
    private static final String[] ALL = {"a", "b", "c", "d"};
    private static final List<String> IP = Collections.singletonList("198.51.100.7");
    private static final long NEXT = 60, PAUSE = 200;

    /** What each server does: so long it takes, and whether it answers then. */
    private final Map<String, long[]> does = new ConcurrentHashMap<>();
    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final SecureServers servers = new SecureServers((server, host) -> {
        asked.add(server);
        final long[] d = does.get(server);
        try {
            Thread.sleep(d[0]);
        } catch (InterruptedException e) {
            return null;
        }
        return d[1] == 0 ? null : host.startsWith("no.") ? Collections.emptyList() : IP;
    }, threads, PAUSE);

    @After public void over() {
        threads.shutdownNow();
    }

    private void does(String server, long ms, boolean answers) {
        does.put(server, new long[]{ms, answers ? 1 : 0});
    }

    private static long ms(long since) {
        return (System.nanoTime() - since) / 1_000_000;
    }

    @Test public void theFirstOneAnswers() {
        for (String s : ALL) does(s, 5, true);
        assertEquals(IP, servers.ask("x", ALL, 5_000, NEXT));
        assertEquals(IP, servers.ask("y", ALL, 5_000, NEXT));
        assertEquals("nobody else is asked", Arrays.asList("a", "a"), asked);
        assertTrue("no such name is an answer, too", servers.ask("no.such", ALL, 5_000, NEXT).isEmpty());
        assertEquals(3, asked.size());
    }

    /** The first two are silent for 2 s, as a filter that drops everything makes them. */
    @Test public void silentOnesAreNotWaitedFor() {
        does("a", 2_000, false);
        does("b", 2_000, false);
        does("c", 20, true);
        does("d", 20, true);
        final long t = System.nanoTime();
        assertEquals(IP, servers.ask("x", ALL, 5_000, NEXT));
        assertTrue("it came after " + ms(t) + " ms", ms(t) < 1_000);
        asked.clear();
        assertEquals(IP, servers.ask("y", ALL, 5_000, NEXT));
        assertEquals("from then on it is asked alone", Collections.singletonList("c"), asked);
    }

    /** A refusal is an answer of its own kind: the next one is asked at once. */
    @Test public void refused() {
        does("a", 0, false);
        does("b", 0, false);
        does("c", 0, false);
        does("d", 0, true);
        assertEquals(IP, servers.ask("x", ALL, 5_000, NEXT));
        assertEquals(Arrays.asList(ALL), asked);
    }

    @Test public void theOneThatAnsweredFallsSilent() {
        for (String s : ALL) does(s, 5, true);
        assertEquals(IP, servers.ask("x", ALL, 5_000, NEXT));
        does("a", 50, false);
        asked.clear();
        assertEquals(IP, servers.ask("y", ALL, 5_000, NEXT));
        assertEquals("once, and then the others", Arrays.asList("a", "b"), asked);
        asked.clear();
        servers.forget();
        does("a", 5, true);
        servers.ask("z", ALL, 5_000, NEXT);
        assertEquals("another network", Collections.singletonList("a"), asked);
        asked.clear();
        servers.ask("z", new String[] {"d"}, 5_000, NEXT);
        assertEquals("other servers, by the user's choice", Collections.singletonList("d"), asked);
    }

    /** Thirty names at once where nothing gets through: they are asked for once, and all of them hear of it. */
    @Test public void onlyOneLooks() throws Exception {
        for (String s : ALL) does(s, 250, false);
        final CountDownLatch over = new CountDownLatch(30);
        final List<Object> said = Collections.synchronizedList(new ArrayList<>());
        final long t = System.nanoTime();
        for (int i = 0; i < 30; i++) {
            final String host = "h" + i;
            threads.execute(() -> {
                said.add(String.valueOf(servers.ask(host, ALL, 5_000, NEXT)));
                over.countDown();
            });
        }
        over.await();
        assertEquals("nobody answers, for all of them", Collections.nCopies(30, "null"), said);
        assertTrue(asked.size() + " questions", asked.size() <= 8);
        assertTrue("after " + ms(t) + " ms", ms(t) < 2_500);
        does("b", 10, true);
        Thread.sleep(PAUSE);
        assertEquals("a question after the pause looks again", IP, servers.ask("later", ALL, 5_000, NEXT));
    }

    @Test public void nobodyWaitsAnyMore() {
        for (String s : ALL) does(s, 400, false);
        assertSame(SecureServers.NOT_ASKED, servers.ask("x", ALL, 0, NEXT));
        assertTrue(asked.isEmpty());
        final long t = System.nanoTime();
        assertNull(servers.ask("x", ALL, 150, NEXT));
        assertTrue("it ends in time", ms(t) < 390);
        servers.forget();
        assertNull("no servers at all", servers.ask("x", new String[0], 1_000, NEXT));
    }

    /** REVIEW R272: on a weak line no server answers in time. One search after the other, with six greetings each, took a fifth of it. */
    @Test public void afterASearchInVainThereIsAPause() throws Exception {
        for (String s : ALL) does(s, 0, false);
        for (long pause : new long[] {PAUSE, 2 * PAUSE, 4 * PAUSE}) {
            asked.clear();
            assertNull(servers.ask("x", ALL, 5_000, NEXT));
            final long t = System.nanoTime();
            assertEquals(4, asked.size());
            asked.clear();
            assertSame("nobody is asked", SecureServers.NOT_ASKED, servers.ask("y", ALL, 5_000, NEXT));
            Thread.sleep(Math.max(1, pause * 3 / 4 - ms(t)));
            assertSame("not yet, of " + pause, SecureServers.NOT_ASKED, servers.ask("y", ALL, 5_000, NEXT));
            assertTrue(asked.isEmpty());
            Thread.sleep(Math.max(1, pause + 20 - ms(t)));
        }
        does("c", 0, true);
        assertEquals("then again", IP, servers.ask("y", ALL, 5_000, NEXT));
        for (String s : ALL) does(s, 0, false);
        assertNull(servers.ask("x", ALL, 5_000, NEXT));
        Thread.sleep(PAUSE + 20);
        asked.clear();
        assertNull("an answer has ended the row: the first pause is a short one again", servers.ask("x", ALL, 5_000, NEXT));
        assertEquals(5, asked.size());
    }

    @Test public void anotherNetworkEndsThePause() {
        for (String s : ALL) does(s, 0, false);
        assertNull(servers.ask("x", ALL, 5_000, NEXT));
        does("a", 0, true);
        assertSame(SecureServers.NOT_ASKED, servers.ask("x", ALL, 5_000, NEXT));
        servers.forget();
        assertEquals(IP, servers.ask("x", ALL, 5_000, NEXT));
    }

    @Test public void onASlowLineTheNextOneWaits() {
        does("a", 300, true);
        for (String s : new String[] {"b", "c", "d"}) does(s, 1_000, true);
        assertEquals(IP, servers.ask("x", ALL, 5_000, 2_000));
        assertEquals(Collections.singletonList("a"), asked);
    }
}
