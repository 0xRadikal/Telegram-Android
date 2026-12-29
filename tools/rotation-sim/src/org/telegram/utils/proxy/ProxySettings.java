package org.telegram.utils.proxy;
public final class ProxySettings {
    public enum Type { SOCKS5, MTPROTO, WEB }
    private final Type type; private final String address, secret; private final int port; private final boolean valid;
    public String identity;
    public ProxySettings(Type type, String address, int port, String secret, boolean valid) { this.type = type; this.address = address; this.port = port; this.secret = secret; this.valid = valid; }
    public Type getType() { return type; } public String getAddress() { return address; } public int getPort() { return port; }
    public String getUser() { return ""; } public String getPassword() { return ""; } public String getSecret() { return secret; }
    public boolean isValid() { return valid; }
    /** As the app's (13.4.4): https://t.me/proxy|socks|webproxy?server=…[&port=…][&secret=…], URLEncoder-encoded. */
    public String getLink() {
        StringBuilder b = new StringBuilder(type == Type.MTPROTO ? "https://t.me/proxy?" : type == Type.WEB ? "https://t.me/webproxy?" : "https://t.me/socks?");
        b.append("server=").append(enc(address));
        if (type != Type.WEB) b.append("&port=").append(port);
        if (secret != null && !secret.isEmpty()) b.append("&secret=").append(enc(secret));
        return b.toString();
    }
    private static String enc(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (java.io.UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }
    /** As the app's: a proxy link to settings, here through the core's parser (which follows the same rules). */
    public static ProxySettings fromUri(android.net.Uri uri) {
        org.telegram.utils.proxy.lists.ProxyLink l = uri == null ? null : org.telegram.utils.proxy.lists.ProxyLink.parse(uri.toString());
        if (l == null) return null;
        Type t = l.type == org.telegram.utils.proxy.lists.ProxyLink.Type.SOCKS5 ? Type.SOCKS5 : l.type == org.telegram.utils.proxy.lists.ProxyLink.Type.WEB ? Type.WEB : Type.MTPROTO;
        return new ProxySettings(t, l.server, l.port, l.secret, true);
    }
    public void toSharedPreferences(android.content.SharedPreferences.Editor editor) { editor.putString("proxy_ip", address); }
}
