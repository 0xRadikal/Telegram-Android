package org.telegram.ui.ActionBar;
public class AlertDialog implements android.content.DialogInterface {
    public static final int ALERT_TYPE_SPINNER = 3;
    public static final int BUTTON_POSITIVE = -1, BUTTON_NEGATIVE = -2, BUTTON_NEUTRAL = -3; // inherited from DialogInterface in the real class
    public interface OnButtonClickListener { void onClick(AlertDialog dialog, int which); }
    public AlertDialog(android.content.Context context, int progressStyle) {}
    public void setCanCancel(boolean value) {}
    public void setOnCancelListener(android.content.DialogInterface.OnCancelListener listener) {} public void showDelayed(long delay) {} public void dismiss() {}
    public static class Builder {
        public Builder(android.content.Context context) {}
        public Builder setTitle(CharSequence title) { return this; } public Builder setMessage(CharSequence message) { return this; }
        public Builder setPositiveButton(CharSequence text, final OnButtonClickListener listener) { return this; }
        public Builder setNegativeButton(CharSequence text, final OnButtonClickListener listener) { return this; }
        public Builder setNeutralButton(CharSequence text, final OnButtonClickListener listener) { return this; }
        public Builder makeRed(int button) { return this; }
        public AlertDialog show() { return null; }
    }
}
