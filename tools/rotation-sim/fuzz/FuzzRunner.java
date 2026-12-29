import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;

/**
 * FuzzRunner <classes> <first seed> <last seed>: every seed with classes of its own, so that nothing is left of the one before.
 * Nothing at all: ListFetcher's timer is a thread, and one that lives on keeps all classes of its seed. In the app there is one;
 * here there was one more for every seed with lists, 1.4 MB each, and 2,500 of them in each run froze a server (2026-12-24).
 */
public final class FuzzRunner {
    public static void main(String[] args) throws Exception {
        final URL[] urls = {new File(args[0]).toURI().toURL()};
        final long from = Long.parseLong(args[1]), to = Long.parseLong(args[2]);
        int bad = 0;
        long checks = 0, signs = 0, again = 0;
        final long[] thin = new long[3];
        long hopeless = 0, inVain = 0;
        final long[] onABadOne = new long[4];
        final java.util.TreeMap<Long, String> slow = new java.util.TreeMap<>(); // the slowest, in per cent of the time that was due
        final java.lang.reflect.Field factory = URL.class.getDeclaredField("factory"), handlers = URL.class.getDeclaredField("handlers");
        factory.setAccessible(true);
        handlers.setAccessible(true);
        for (long seed = from; seed <= to; seed++) {
            factory.set(null, null);                            // SimHttp's of the seed before: Java allows one for the whole process
            ((java.util.Map<?, ?>) handlers.get(null)).clear();
            try (URLClassLoader l = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
                final String said = (String) l.loadClass("org.telegram.messenger.Fuzz").getMethod("run", long.class).invoke(null, seed);
                checks += ((java.util.List<?>) l.loadClass("org.telegram.tgnet.ConnectionsManager").getField("checks").get(null)).size();
                for (Object line : (java.util.List<?>) l.loadClass("org.telegram.messenger.FileLog").getField("lines").get(null)) {
                    if (((String) line).contains("an outage? asking")) signs++;
                    if (((String) line).endsWith(", second try")) again++;
                }
                final Class<?> f = l.loadClass("org.telegram.messenger.Fuzz");
                slow.put(f.getField("restMs").getLong(null) * 1_000_000 + seed, "seed " + seed + ": " + f.getField("work").get(null));
                if (slow.size() > 12) slow.pollFirstEntry();
                for (int i = 0; i < 3; i++) thin[i] += ((int[]) f.getField("thin").get(null))[i];
                if (((int[]) f.getField("thin").get(null))[1] > 0) System.err.println("called dead on a thin line: seed " + seed + ", " + ((int[]) f.getField("thin").get(null))[1]);
                hopeless += ((int[]) f.getField("hopeless").get(null))[0];
                for (int i = 0; i < 4; i++) onABadOne[i] += ((long[]) f.getField("onABadOne").get(null))[i];
                inVain = Math.max(inVain, ((int[]) f.getField("hopeless").get(null))[1]);
                if (said != null) {
                    bad++;
                    System.err.println("seed " + seed + "\n    " + said);
                }
                final java.lang.reflect.Field timer = l.loadClass("org.telegram.utils.proxy.lists.ListFetcher").getDeclaredField("watchdog");
                timer.setAccessible(true);
                if (timer.get(null) != null) {
                    ((java.util.Timer) timer.get(null)).cancel();
                    timer.set(null, null);
                }
            }
        }
        System.err.println((to - from + 1) + " runs, " + bad + " with something wrong, " + checks + " checks, " + again + " of them second tries, " + signs + " to tell an outage from a dead proxy");
        if (hopeless > 0) System.err.println("nobody could take a dead proxy's place in " + hopeless + " runs: at most " + inVain / 10.0 + " checks a minute there, in the long run");
        for (int i = 0; i < 4; i += 2) {
            if (onABadOne[i + 1] > 0) System.err.println((i == 0 ? "left with a dead proxy though another one works: " : "left with one whose connection breaks off though another one's lasts: ")
                    + onABadOne[i + 1] + " times, " + Math.round(onABadOne[i] / 100.0 / onABadOne[i + 1]) / 10.0 + " s each time");
        }
        if (thin[0] > 0) System.err.println("on a thin line: " + thin[1] + " of " + thin[0] + " working proxies called dead (" + Math.round(1000.0 * thin[1] / thin[0]) / 10.0 + " %), "
                + thin[2] + " switches away from a working one");
        if (to > from) {
            System.err.println("the slowest to come to rest:");
            for (java.util.Map.Entry<Long, String> e : slow.descendingMap().entrySet()) System.err.println("    " + e.getKey() / 1_000_000 + " %  " + e.getValue());
        }
        System.exit(bad == 0 ? 0 : 1);
    }
}
