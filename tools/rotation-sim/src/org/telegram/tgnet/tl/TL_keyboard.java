package org.telegram.tgnet.tl;
import org.telegram.tgnet.TLObject;
import java.util.ArrayList;
/** Stub: inline keyboards as Telegram's TL_keyboard has them (rows of buttons, a button's type carries its URL). */
public class TL_keyboard {
    public static abstract class InlineButtonType extends TLObject { }
    public static class TL_inlineButtonTypeUrl extends InlineButtonType { public String url; }
    public static class TL_inlineButtonTypeCallback extends InlineButtonType { }
    public static class KeyboardInlineButton extends TLObject { public String text; public InlineButtonType type; }
    public static class KeyboardInlineButtonRow extends TLObject { public ArrayList<KeyboardInlineButton> buttons = new ArrayList<>(); }
}
