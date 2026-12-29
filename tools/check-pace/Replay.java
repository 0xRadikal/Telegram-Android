import org.telegram.utils.proxy.lists.CheckPace;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/** For alike.py: reads "startedAt now answered fakeTls worked" lines, "quick now",
 * "disprove" and "new", and prints the pace after each, and whether its proof is in doubt. */
public final class Replay {
    public static void main(String[] args) throws Exception {
        CheckPace p = new CheckPace(8);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        StringBuilder out = new StringBuilder();
        for (String line; (line = in.readLine()) != null; ) {
            String[] x = line.split(" ");
            if (x[0].equals("new")) p = new CheckPace(8);
            else if (x[0].equals("quick")) p.linkIsQuick(Long.parseLong(x[1]));
            else if (x[0].equals("disprove")) p.disprove();
            else p.finished(Long.parseLong(x[0]), Long.parseLong(x[1]), x[2].equals("1"), x[3].equals("1"), x[4].equals("1"));
            out.append(p.limit()).append(' ').append(p.patienceMs()).append(p.inDoubt() ? " 1\n" : " 0\n");
        }
        System.out.print(out);
    }
}
