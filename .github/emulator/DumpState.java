import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.StateCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Emulator test tool (not part of the app): prints the Proxy Lists state saved in a copy of the app's
 * shared_prefs/mainconfig.xml ("proxy_lists_v1", Base64 of StateCodec) as JSON, decoded by the app's own core code.
 * Usage: java -cp build/dump DumpState mainconfig.xml
 */
public final class DumpState {
    /**
     * A field that only newer cores have (autoUpdate and updateIntervalMinutes came in round 11), read by reflection:
     * the workflow compiles this tool against the core of the build under test, which may predate the field. JSON null
     * when that core does not have it.
     */
    private static String optional(Object o, String field) {
        try {
            return String.valueOf(o.getClass().getField(field).get(o));
        } catch (ReflectiveOperationException e) {
            return "null";
        }
    }

    /** A string field only newer cores have (M5: the curator check), quoted; JSON null otherwise. */
    private static String optionalStr(Object o, String field) {
        try {
            Object v = o.getClass().getField(field).get(o);
            return v == null ? "null" : q(String.valueOf(v));
        } catch (ReflectiveOperationException e) {
            return "null";
        }
    }

    /** The size of a collection field only newer cores have (round 12: a list's deleted proxies); JSON null otherwise. */
    private static String optionalSize(Object o, String field) {
        try {
            return String.valueOf(((java.util.Collection<?>) o.getClass().getField(field).get(o)).size());
        } catch (ReflectiveOperationException | ClassCastException e) {
            return "null";
        }
    }

    /**
     * --age mainconfig.xml PART MS: the one list whose link contains PART was last updated, and last tried, MS earlier.
     * Prints the whole file with that state, encoded by the app's own codec: written back while the app is stopped, the
     * app's next start finds the list due and refreshes it in the background (REVIEW R184, the network lab).
     */
    private static void age(String file, String part, long ms) throws Exception {
        rewrite(file, part, ms, null);
    }

    /**
     * --moved mainconfig.xml PART NEW_URL MS: the same, and the list's source now has what is at NEW_URL: its link is that
     * one, and the validators and mirrors of the old content are forgotten. The results of the proxies' checks are MS older
     * as well. It stands for a list whose owner has replaced its proxies since the app's last update (REVIEW R195).
     */
    private static void rewrite(String file, String part, long ms, String newUrl) throws Exception {
        String xml = new String(Files.readAllBytes(Paths.get(file)), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("<string name=\"proxy_lists_v1\">([^<]*)</string>").matcher(xml);
        if (!m.find()) throw new IllegalStateException("no proxy_lists_v1 in " + file);
        ListsState s = StateCodec.decode(Base64.getDecoder().decode(m.group(1).trim()));
        if (s == null) throw new IllegalStateException("proxy_lists_v1 is not readable");
        int n = 0;
        for (ListsState.ListInfo l : s.lists) {
            if (l.sourceValue != null && l.sourceValue.contains(part)) {
                l.lastUpdatedAt -= ms;
                l.lastAttemptAt -= ms;
                if (newUrl != null) {
                    l.sourceValue = newUrl;
                    l.etag = null;
                    l.lastModified = null;
                    l.mirrors.clear();
                }
                n++;
            }
        }
        if (n != 1) throw new IllegalStateException(n + " lists have " + part + " in their link");
        if (newUrl != null) {
            for (ListsState.ProxyMeta p : s.proxies.values()) {
                if (p.lastCheckAt > 0) p.lastCheckAt -= ms;
                if (p.lastOkAt > 0) p.lastOkAt -= ms;
            }
        }
        String encoded = Base64.getEncoder().encodeToString(StateCodec.encode(s));
        System.out.print(xml.substring(0, m.start(1)) + encoded + xml.substring(m.end(1)));
    }

    /** --checks mainconfig.xml MS: every result of a check is MS older, so that the app's screens ask them all again (R203). */
    private static void ageChecks(String file, long ms) throws Exception {
        String xml = new String(Files.readAllBytes(Paths.get(file)), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("<string name=\"proxy_lists_v1\">([^<]*)</string>").matcher(xml);
        if (!m.find()) throw new IllegalStateException("no proxy_lists_v1 in " + file);
        ListsState s = StateCodec.decode(Base64.getDecoder().decode(m.group(1).trim()));
        if (s == null) throw new IllegalStateException("proxy_lists_v1 is not readable");
        for (ListsState.ProxyMeta p : s.proxies.values()) {
            if (p.lastCheckAt > 0) p.lastCheckAt -= ms;
            if (p.lastOkAt > 0) p.lastOkAt -= ms;
        }
        System.out.print(xml.substring(0, m.start(1)) + Base64.getEncoder().encodeToString(StateCodec.encode(s)) + xml.substring(m.end(1)));
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("--checks")) {
            ageChecks(args[1], Long.parseLong(args[2]));
            return;
        }
        if (args.length == 4 && args[0].equals("--age")) {
            age(args[1], args[2], Long.parseLong(args[3]));
            return;
        }
        if (args.length == 5 && args[0].equals("--moved")) {
            rewrite(args[1], args[2], Long.parseLong(args[4]), args[3]);
            return;
        }
        String xml = new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("<string name=\"proxy_lists_v1\">([^<]*)</string>").matcher(xml);
        if (!m.find()) {
            System.out.println("{\"present\":false}");
            return;
        }
        ListsState s = StateCodec.decode(Base64.getDecoder().decode(m.group(1).trim()));
        if (s == null) {
            System.out.println("{\"present\":true,\"readable\":false}");
            return;
        }
        StringBuilder b = new StringBuilder("{\"present\":true,\"readable\":true,\"lists\":[");
        for (int i = 0; i < s.lists.size(); i++) {
            ListsState.ListInfo l = s.lists.get(i);
            if (i > 0) b.append(',');
            b.append("{\"id\":").append(q(l.id)).append(",\"sourceType\":").append(q(l.sourceType))
                    .append(",\"sourceValue\":").append(q(l.sourceValue)).append(",\"title\":").append(q(l.title))
                    .append(",\"providerTitle\":").append(q(l.providerTitle))
                    .append(",\"lastUpdatedAt\":").append(l.lastUpdatedAt).append(",\"lastAttemptAt\":").append(l.lastAttemptAt)
                    .append(",\"lastError\":").append(q(l.lastError)).append(",\"failStreak\":").append(l.failStreak)
                    .append(",\"autoUpdate\":").append(optional(l, "autoUpdate"))
                    .append(",\"updateIntervalMinutes\":").append(optional(l, "updateIntervalMinutes"))
                    .append(",\"autoSwitch\":").append(optional(l, "autoSwitch"))
                    .append(",\"deleted\":").append(optionalSize(l, "deleted"))
                    .append(",\"providerChannel\":").append(q(l.providerChannel))
                    .append(",\"curatorVerified\":").append(l.curatorVerified)
                    .append(",\"curatorChannel\":").append(optionalStr(l, "curatorChannel"))
                    .append(",\"curatorVerifiedBy\":").append(optionalStr(l, "curatorVerifiedBy"))
                    .append(",\"curatorCheckedAt\":").append(optional(l, "curatorCheckedAt"))
                    .append(",\"curatorCheckFailed\":").append(optional(l, "curatorCheckFailed"))
                    .append(",\"curatorPostedBy\":").append(optionalStr(l, "curatorPostedBy"));
            b.append(",\"mirrors\":[");   // learned from the primary's last fetch (tag 26, since M2)
            for (int j = 0; j < l.mirrors.size(); j++) {
                if (j > 0) b.append(',');
                b.append(q(l.mirrors.get(j)));
            }
            b.append(']');
            List<ListsState.Membership> ms = new ArrayList<>();
            for (ListsState.Membership x : s.memberships) {
                if (x.listId.equals(l.id)) ms.add(x);
            }
            ms.sort(Comparator.comparingInt(x -> x.position));
            b.append(",\"members\":[");
            for (int j = 0; j < ms.size(); j++) {
                if (j > 0) b.append(',');
                b.append("{\"id\":").append(q(ms.get(j).proxyId)).append(",\"country\":").append(q(ms.get(j).country))
                        .append(",\"name\":").append(q(ms.get(j).providerName)).append('}');
            }
            b.append("]}");
        }
        b.append("],\"proxies\":{");
        boolean first = true;
        for (Map.Entry<String, ListsState.ProxyMeta> e : s.proxies.entrySet()) {
            ListsState.ProxyMeta p = e.getValue();
            if (!first) b.append(',');
            first = false;
            b.append(q(e.getKey())).append(":{\"lastCheckAt\":").append(p.lastCheckAt).append(",\"lastOkAt\":").append(p.lastOkAt)
                    .append(",\"latency\":").append(p.lastGoodLatencyMs).append(",\"failStreak\":").append(p.failStreak)
                    .append(",\"pinned\":").append(p.pinned).append('}');
        }
        b.append("}}");
        System.out.println(b);
    }

    private static String q(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }
}
