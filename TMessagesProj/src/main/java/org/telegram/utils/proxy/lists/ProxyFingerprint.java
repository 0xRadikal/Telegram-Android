package org.telegram.utils.proxy.lists;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * SPEC §7.3: the bot start parameter for "Report a problem":
 * "pl_" + base64url(first 12 bytes of SHA-256(identity)), 19 characters, within the bot limit
 * (A-Z a-z 0-9 _ -, at most 64). Identifies a proxy, never a user.
 */
public final class ProxyFingerprint {
    private ProxyFingerprint() {}

    public static String startParam(String identity) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            byte[] head = new byte[12];
            System.arraycopy(digest, 0, head, 0, 12);
            return "pl_" + Base64Lite.encodeUrlNoPadding(head);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required on every Java platform", e);
        }
    }
}
