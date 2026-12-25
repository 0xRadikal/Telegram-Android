import java.io.File;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes org/telegram/messenger/R.java for type-checking: every field of the R classes in a build's R.jar, plus the
 * strings of a strings.xml that the build does not have yet (new strings of the change being checked).
 * Usage: java GenR.java <R.jar> <strings.xml> <out dir>
 */
public class GenR {
    public static void main(String[] a) throws Exception {
        File jar = new File(a[0]);
        List<String> inner = new ArrayList<>();
        try (JarFile jf = new JarFile(jar)) {
            for (Enumeration<JarEntry> e = jf.entries(); e.hasMoreElements(); ) {
                String n = e.nextElement().getName();
                if (n.startsWith("org/telegram/messenger/R$") && n.endsWith(".class")) {
                    inner.add(n.substring("org/telegram/messenger/R$".length(), n.length() - 6));
                }
            }
        }
        Collections.sort(inner);
        Set<String> xmlStrings = new LinkedHashSet<>();
        Matcher m = Pattern.compile("<string name=\"([A-Za-z0-9_]+)\"").matcher(new String(Files.readAllBytes(new File(a[1]).toPath()), StandardCharsets.UTF_8));
        final java.util.Set<String> duplicates = new java.util.TreeSet<>();
        while (m.find()) {
            if (xmlStrings.contains(m.group(1))) duplicates.add(m.group(1));
            xmlStrings.add(m.group(1));
        }
        // The resource merge refuses a name defined twice ("Found item String/X more than one time", build of 1770c70);
        // javac cannot see that, so it is checked here.
        if (!duplicates.isEmpty()) {
            System.err.println("strings.xml defines these names more than once: " + duplicates);
            System.exit(3);
        }
        File out = new File(a[2], "org/telegram/messenger/R.java");
        out.getParentFile().mkdirs();
        int added = 0;
        try (URLClassLoader cl = new URLClassLoader(new URL[]{jar.toURI().toURL()}, null);
             PrintWriter w = new PrintWriter(out, "UTF-8")) {
            w.println("package org.telegram.messenger;");
            w.println("public final class R {");
            for (String name : inner) {
                Class<?> c = Class.forName("org.telegram.messenger.R$" + name, false, cl);
                w.println("  public static final class " + name + " {");
                Set<String> seen = new LinkedHashSet<>();
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) continue;
                    seen.add(f.getName());
                    w.println("    public static " + (f.getType() == int[].class ? "int[] " + f.getName() + " = new int[0];" : "int " + f.getName() + ";"));
                }
                if (name.equals("string")) {
                    for (String s : xmlStrings) {
                        if (seen.add(s)) {
                            w.println("    public static int " + s + ";");
                            added++;
                        }
                    }
                }
                w.println("  }");
            }
            w.println("}");
        }
        System.out.println("R.java: " + inner.size() + " classes, " + added + " strings from strings.xml not in the build");
    }
}
