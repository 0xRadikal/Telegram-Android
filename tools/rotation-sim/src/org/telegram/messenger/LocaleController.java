package org.telegram.messenger;
/** Stub: a string is its resource name, and a formatted one its name with the arguments ("Name(a, b)"). */
public class LocaleController {
    public static String getString(int res) { return name(res); }
    public static String formatString(int res, Object... args) {
        StringBuilder b = new StringBuilder(name(res)).append('(');
        for (int i = 0; i < args.length; i++) b.append(i > 0 ? ", " : "").append(args[i]);
        return b.append(')').toString();
    }
    private static String name(int res) {
        for (java.lang.reflect.Field f : R.string.class.getFields()) {
            try { if (f.getInt(null) == res) return f.getName(); } catch (IllegalAccessException ignore) { }
        }
        return "#" + res;
    }
}
