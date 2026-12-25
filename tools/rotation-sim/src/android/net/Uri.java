package android.net;
public abstract class Uri {
    /** As Android's: never null; getHost() is null when the text has no host. */
    public static Uri parse(final String s) {
        return new Uri() {
            @Override public String getHost() {
                try { return new java.net.URI(s).getHost(); } catch (Exception e) { return null; }
            }
            @Override public String toString() { return s; }
        };
    }
    /** As Android's Uri.encode(s): letters, digits and "_-!.~'()*" stay; every other UTF-8 byte is %XX (upper case). */
    public static String encode(String s) {
        if (s == null) return null;
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            char c = (char) (x & 0xff);
            if (c < 128 && (Character.isLetterOrDigit(c) || "_-!.~'()*".indexOf(c) >= 0)) b.append(c);
            else b.append('%').append(String.format("%02X", x & 0xff));
        }
        return b.toString();
    }
    public abstract String getHost();
}
