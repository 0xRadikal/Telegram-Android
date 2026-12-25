package org.telegram.utils.network;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class FileMirrorTest {
    private static final long DAY = 24 * 3600_000L, NOW = 1_800_000_000_000L;
    private static final String[] HOSTS = {"a", "b", "c"};

    @Rule public TemporaryFolder dir = new TemporaryFolder();
    private File copy;
    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    /** What a host does: a file, "refuse", "silent", or a delay in ms and a file: "300:file". */
    private final Map<String, String> says = Collections.synchronizedMap(new HashMap<>());

    @Before public void noCopy() {
        copy = new File(dir.getRoot(), "js/script.js");
        for (String h : HOSTS) says.put(h, "file");
    }

    private FileMirror mirror() {
        return new FileMirror(HOSTS, host -> {
            asked.add(host);
            String s = says.get(host);
            if (s.equals("refuse")) throw new IOException("refused");
            if (s.equals("none")) return null;
            if (s.equals("silent")) Thread.sleep(60_000);
            int colon = s.indexOf(':');
            if (colon > 0) Thread.sleep(Long.parseLong(s.substring(0, colon)));
            return s.substring(colon + 1).getBytes();
        }, copy, 4 * DAY, 150, 1_000);
    }

    private static String text(byte[] b) {
        return b == null ? null : new String(b);
    }

    @Test public void theFirstHostAnswersAndTheCopyIsKept() throws Exception {
        FileMirror m = mirror();
        assertEquals("file", text(m.get(0, NOW)));
        assertArrayEquals("file".getBytes(), Files.readAllBytes(copy.toPath()));
        says.put("a", "newer");
        assertEquals("the copy may be kept for 4 days", "file", text(m.get(0, NOW + 4 * DAY - 1)));
        assertEquals("also by the app's next run", "file", text(mirror().get(0, NOW + DAY)));
        assertEquals(Collections.singletonList("a"), asked);
        assertEquals("newer", text(m.get(0, NOW + 4 * DAY)));
        assertEquals("newer", text(m.get(0, NOW + 8 * DAY - 1)));
        assertEquals(Arrays.asList("a", "a"), asked);
    }

    @Test public void aHostThatRefusesCostsNoTime() {
        says.put("a", "refuse");
        says.put("b", "none");
        long t = System.nanoTime();
        assertEquals("file", text(mirror().get(0, NOW)));
        assertTrue((System.nanoTime() - t) / 1_000_000 < 140);
        assertEquals(Arrays.asList("a", "b", "c"), asked);
    }

    @Test public void aSilentHostCostsAMomentAndTheNextTimeNothing() {
        says.put("a", "silent");
        FileMirror m = mirror();
        long t = System.nanoTime();
        assertEquals("file", text(m.get(0, NOW)));
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertTrue("the second after " + ms, ms >= 140 && ms < 600);
        asked.clear();
        assertEquals("file", text(m.get(0, NOW + 5 * DAY)));
        assertEquals("the one that answered is asked first", Collections.singletonList("b"), asked);
    }

    @Test public void aSlowHostStillCounts() {
        says.put("a", "400:slow");
        says.put("b", "silent");
        says.put("c", "refuse");
        assertEquals("slow", text(mirror().get(0, NOW)));
        assertEquals(Arrays.asList("a", "b", "c"), asked);
    }

    @Test public void nobodyAnswers() {
        for (String h : HOSTS) says.put(h, "silent");
        FileMirror m = mirror();
        long t = System.nanoTime();
        assertNull("and there never was a copy", m.get(0, NOW));
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertTrue("after " + ms, ms >= 900 && ms < 1_500);
        for (String h : HOSTS) says.put(h, "refuse");
        t = System.nanoTime();
        assertNull(m.get(0, NOW));
        assertTrue("all refuse: at once", (System.nanoTime() - t) / 1_000_000 < 300);
    }

    @Test public void anOldCopyIsBetterThanNone() {
        FileMirror m = mirror();
        assertEquals("file", text(m.get(0, NOW)));
        for (String h : HOSTS) says.put(h, "refuse");
        assertEquals("file", text(m.get(0, NOW + 300 * DAY)));
        assertEquals("file", text(mirror().get(0, NOW + 300 * DAY)));
        says.put("c", "newer");
        assertEquals("newer", text(m.get(0, NOW + 300 * DAY)));
    }

    /** Pages name the version they want, script.js?65: a copy from before it does not do. */
    @Test public void aNewerVersionIsAskedFor() {
        FileMirror m = mirror();
        assertEquals("file", text(m.get(64, NOW)));
        says.put("a", "v65");
        assertEquals("an older page", "file", text(m.get(59, NOW + 1)));
        assertEquals("v65", text(m.get(65, NOW + 2)));
        assertEquals("v65", text(m.get(65, NOW + 3)));
        assertEquals("v65", text(mirror().get(65, NOW + 4)));
        assertEquals("a page that names none does not forget it", "v65", text(m.get(0, NOW + 5)));
        assertEquals(2, asked.size());
        says.put("a", "refuse");
        says.put("b", "refuse");
        says.put("c", "refuse");
        assertEquals("nobody has the next one", "v65", text(m.get(66, NOW + 6)));
        says.put("b", "again");
        assertEquals("four days later, a page that names none", "again", text(m.get(0, NOW + 5 * DAY)));
        final int before = asked.size();
        assertEquals("again", text(m.get(65, NOW + 5 * DAY + 1)));
        assertEquals("the version is not forgotten", before, asked.size());
    }

    /** The clock was set back: the copy is from the future, and nobody knows how old it is. */
    @Test public void theClockWasSetBack() {
        FileMirror m = mirror();
        assertEquals("file", text(m.get(0, NOW)));
        says.put("a", "newer");
        assertEquals("newer", text(m.get(0, NOW - 10 * DAY)));
    }

    @Test public void aCopyThatCannotBeKeptOrRead() throws Exception {
        assertTrue(copy.getParentFile().createNewFile()); // a file where the folder should be
        FileMirror m = mirror();
        assertEquals("file", text(m.get(0, NOW)));
        assertEquals("file", text(m.get(0, NOW)));
        assertEquals("asked for each time", 2, asked.size());
        assertTrue(copy.getParentFile().delete());
        assertEquals("file", text(m.get(0, NOW)));
        Files.write(new File(copy.getPath() + ".version").toPath(), "x".getBytes());
        assertEquals("file", text(m.get(1, NOW)));
        assertEquals(4, asked.size());
    }

    @Test public void twoAtOnceAskOnce() throws Exception {
        says.put("a", "200:file");
        FileMirror m = mirror();
        String[] got = new String[2];
        Thread t = new Thread(() -> got[0] = text(m.get(0, NOW)));
        t.start();
        got[1] = text(m.get(0, NOW));
        t.join();
        assertEquals("file", got[0]);
        assertEquals("file", got[1]);
        assertEquals("a", asked.get(0));
        assertEquals("the second one gets the copy", 1, Collections.frequency(asked, "a"));
    }
}
