package org.telegram.messenger;
import org.telegram.tgnet.TLRPC;
/** Stub: the fields of Telegram's MessageObject that Proxy List cards read. */
public class MessageObject {
    public static final int TYPE_TEXT = 0, TYPE_PHOTO = 1;
    public int type = TYPE_TEXT;
    public int currentAccount;
    public TLRPC.Message messageOwner;
    public boolean isRestrictedMessage, linksHidden, sponsored;
    public MessageObject(TLRPC.Message m) { messageOwner = m; }
    public boolean isSponsored() { return sponsored; }
    /** As the real one for messages without paid or extended media. */
    public static TLRPC.MessageMedia getMedia(TLRPC.Message m) { return m.media; }
}
