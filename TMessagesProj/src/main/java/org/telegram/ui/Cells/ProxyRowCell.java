package org.telegram.ui.Cells;

import static org.telegram.messenger.LocaleController.getString;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.ProxyCheckScheduler;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.utils.proxy.ProxySettings;

/**
 * Proxy Lists (PLAN §3.2, §3.3): a proxy of a list. The status texts of ProxyListActivity's own proxy row
 * (TextDetailProxyCell); the title is the proxy's name when the list gives one. The ping stands apart at the end of
 * the row, in the status's color, so a long list reads at a glance (REVIEW R125). Status follows the live ProxyInfo
 * fields that the check scheduler sets.
 */
public class ProxyRowCell extends FrameLayout implements Theme.Colorable, ItemOptions.ScrimView {

    private final TextView textView;
    private final StatusText valueTextView;
    private final TextView pingView;
    private SharedConfig.ProxyInfo info;
    private Drawable checkDrawable;
    private boolean divider;
    private int colorKey = -1;
    private String shownAddress; // "server:port" before the status, under a name (PLAN §3.2: same names stay told apart)
    private static final int PING_SPACE = 92; // dp kept free for the ping at the row's end
    private int pingBackgroundColor; // the color of the ping's background drawable: a new one only when it changes
    private Drawable pinDrawable; // tinted again on a theme switch (R139)
    // Round 13: several proxies of a list can be selected at once, as in My Proxies (TextDetailProxyCell's checkbox).
    private final CheckBox2 checkBox;
    private boolean selectionEnabled;
    private float selectionProgress;
    private ValueAnimator selectionAnimator;
    /** While the checkbox shows, the texts end 32dp earlier: moved aside, they would run under the ping. */
    private boolean textsNarrow;

    public ProxyRowCell(Context context) {
        super(context);

        textView = new TextView(context);
        ThemeBind.textColor(textView, Theme.key_windowBackgroundWhiteBlackText);
        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        textView.setSingleLine(true);
        textView.setEllipsize(TextUtils.TruncateAt.END);
        textView.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
        // WRAP_CONTENT keeps the pin right after the name rather than at the far edge; the ping's place stays free.
        addView(textView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LocaleController.isRTL ? PING_SPACE : 21, 10, LocaleController.isRTL ? 21 : PING_SPACE, 0));

        valueTextView = new StatusText(context);
        valueTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        valueTextView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        valueTextView.setSingleLine(true);
        valueTextView.setCompoundDrawablePadding(AndroidUtilities.dp(6));
        valueTextView.setEllipsize(TextUtils.TruncateAt.END);
        addView(valueTextView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LocaleController.isRTL ? PING_SPACE : 21, 35, LocaleController.isRTL ? 21 : PING_SPACE, 0));

        pingView = new TextView(context);
        pingView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        pingView.setTypeface(AndroidUtilities.bold());
        pingView.setSingleLine(true);
        pingView.setGravity(Gravity.CENTER);
        pingView.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
        pingView.setVisibility(GONE);
        addView(pingView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 18, 0, 18, 0));

        checkBox = new CheckBox2(context, 21);
        checkBox.setColor(Theme.key_checkbox, Theme.key_radioBackground, Theme.key_checkboxCheck);
        checkBox.setDrawBackgroundAsArc(14);
        checkBox.setVisibility(GONE);
        addView(checkBox, LayoutHelper.createFrame(24, 24, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 16, 0, 16, 0));

        setWillNotDraw(false);
    }

    /**
     * Selection mode (round 13): a checkbox at the row's start, the texts moved aside to make room, as Telegram's own
     * proxy rows do (ProxyListActivity.TextDetailProxyCell.setSelectionEnabled).
     */
    public void setSelectionEnabled(boolean enabled, boolean animated) {
        if (selectionAnimator != null) {
            if (selectionEnabled == enabled && animated) {
                return; // already on its way there
            }
            selectionAnimator.removeAllListeners();
            selectionAnimator.cancel();
            selectionAnimator = null;
        }
        selectionEnabled = enabled;
        final float target = enabled ? 1f : 0f;
        if (!animated || selectionProgress == target) {
            applySelectionProgress(target);
            return;
        }
        // From where it is: a reversal half-way goes back from there.
        selectionAnimator = ValueAnimator.ofFloat(selectionProgress, target).setDuration(200);
        selectionAnimator.setInterpolator(CubicBezierInterpolator.DEFAULT);
        selectionAnimator.addUpdateListener(a -> applySelectionProgress((float) a.getAnimatedValue()));
        selectionAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                selectionAnimator = null;
                applySelectionProgress(target);
            }
        });
        selectionAnimator.start();
    }

    private void applySelectionProgress(float value) {
        selectionProgress = value;
        setTextsNarrow(value > 0f);
        final float shift = AndroidUtilities.dp(32) * value * (LocaleController.isRTL ? -1 : 1);
        textView.setTranslationX(shift);
        valueTextView.setTranslationX(shift);
        checkBox.setTranslationX(AndroidUtilities.dp(32) * (value - 1f) * (LocaleController.isRTL ? -1 : 1));
        checkBox.setAlpha(value);
        final float scale = 0.5f + value * 0.5f;
        checkBox.setScaleX(scale);
        checkBox.setScaleY(scale);
        checkBox.setVisibility(value > 0f ? VISIBLE : GONE);
    }

    private void setTextsNarrow(boolean narrow) {
        if (textsNarrow == narrow) {
            return;
        }
        textsNarrow = narrow;
        final int end = AndroidUtilities.dp(PING_SPACE + (narrow ? 32 : 0));
        for (View v : new View[]{textView, valueTextView}) {
            final FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
            if (LocaleController.isRTL) {
                lp.leftMargin = end;
            } else {
                lp.rightMargin = end;
            }
            v.setLayoutParams(lp);
        }
    }

    public void setItemSelected(boolean selected, boolean animated) {
        checkBox.setChecked(selected, animated);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(64) + (divider ? 1 : 0), MeasureSpec.EXACTLY));
    }

    /**
     * @param name   the proxy's name (the user's, else the list's), or null for its address
     * @param pinned shows a pin after the name (PLAN §3.6: kept when the list updates)
     */
    public void setProxy(SharedConfig.ProxyInfo proxyInfo, String name, boolean pinned, boolean divider) {
        info = proxyInfo;
        this.divider = divider;
        final boolean named = !TextUtils.isEmpty(name);
        textView.setText(named ? name : address(proxyInfo.settings));
        shownAddress = named ? address(proxyInfo.settings) : null;
        Drawable pin = null;
        if (pinned) {
            if (pinDrawable == null) {
                final Drawable d = ContextCompat.getDrawable(getContext(), R.drawable.msg_pin_mini);
                pinDrawable = d != null ? d.mutate() : null;
            }
            pin = pinDrawable;
            tintPin();
        }
        textView.setCompoundDrawablePadding(AndroidUtilities.dp(4));
        textView.setCompoundDrawablesWithIntrinsicBounds(LocaleController.isRTL ? pin : null, null, LocaleController.isRTL ? null : pin, null);
        updateStatus();
        requestLayout();
    }

    public SharedConfig.ProxyInfo getProxy() {
        return info;
    }

    public static String address(ProxySettings settings) {
        return settings.getType() == ProxySettings.Type.WEB
                ? settings.getAddress() + " (WEB)"
                : settings.getAddress() + ":" + settings.getPort();
    }

    /** The same rules as TextDetailProxyCell.updateStatus. */
    public void updateStatus() {
        if (info == null) {
            return;
        }
        final boolean current = SharedConfig.currentProxy == info && SharedConfig.isProxyEnabled();
        final int key;
        boolean showPing = false;
        final String status;
        if (current) {
            final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
            if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
                key = Theme.key_windowBackgroundWhiteBlueText6;
                status = getString(R.string.Connected);
                // Round 14: while it is being checked its old ping is not shown; the answer brings the new one.
                showPing = info.ping != 0 && !info.checking;
            } else {
                key = Theme.key_windowBackgroundWhiteGrayText2;
                status = getString(R.string.Connecting);
            }
        } else if (info.checking) {
            key = Theme.key_windowBackgroundWhiteGrayText2;
            status = getString(R.string.Checking);
        } else if (info.available && ProxyCheckScheduler.getInstance().isDropping(info)) {
            key = Theme.key_windowBackgroundWhiteGrayText2;
            status = getString(R.string.ProxyListUnstable); // it answers, and its connection does not last
            showPing = info.ping != 0;
        } else if (info.available) {
            key = Theme.key_windowBackgroundWhiteGreenText;
            status = getString(R.string.Available);
            showPing = info.ping != 0;
        } else if (ProxyCheckScheduler.getInstance().isUntested(info)) {
            key = Theme.key_windowBackgroundWhiteGrayText2;
            status = getString(R.string.ProxyListNotTested);
        } else {
            key = Theme.key_text_RedRegular;
            status = getString(R.string.Unavailable);
        }
        valueTextView.setStatus(shownAddress, status);
        if (showPing) {
            pingView.setText(LocaleController.formatString(R.string.ProxyListPingMs, info.ping));
            pingView.setContentDescription(LocaleController.formatString(R.string.Ping, info.ping));
        }
        pingView.setVisibility(showPing ? VISIBLE : GONE);
        colorKey = key;
        applyColor(current);
    }

    private void applyColor(boolean current) {
        final int color = Theme.getColor(colorKey);
        valueTextView.setTextColor(color);
        pingView.setTextColor(color);
        if (pingView.getBackground() == null || pingBackgroundColor != color) {
            pingBackgroundColor = color;
            pingView.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(9), Theme.multAlpha(color, .12f)));
        }
        if (current) {
            if (checkDrawable == null) {
                final Drawable d = ContextCompat.getDrawable(getContext(), R.drawable.proxy_check);
                if (d == null) {
                    return;
                }
                checkDrawable = d.mutate();
            }
            checkDrawable.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.MULTIPLY));
            if (LocaleController.isRTL) {
                valueTextView.setCompoundDrawablesWithIntrinsicBounds(null, null, checkDrawable, null);
            } else {
                valueTextView.setCompoundDrawablesWithIntrinsicBounds(checkDrawable, null, null, null);
            }
        } else {
            valueTextView.setCompoundDrawablesWithIntrinsicBounds(null, null, null, null);
        }
    }

    private void tintPin() {
        if (pinDrawable != null) {
            pinDrawable.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
        }
    }

    @Override
    public void updateColors() {
        tintPin();
        textView.invalidate();
        if (colorKey != -1) {
            applyColor(info != null && SharedConfig.currentProxy == info && SharedConfig.isProxyEnabled());
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateStatus();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (divider) {
            canvas.drawLine(LocaleController.isRTL ? 0 : AndroidUtilities.dp(20), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(20) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
        }
    }

    /**
     * Round 15: a proxy row's second line, "server:port · status" under a name, else the status alone, here and in My
     * Proxies (ProxyListActivity.TextDetailProxyCell). When the line does not fit (a narrow screen, a long host, the
     * checkbox out), the address gives way in its middle and the status stays whole. Cut at the line's end it lost the
     * status, the part a row is read for: "72.14.155.147:443 · Conne..." on a 360dp screen (emulator run 49447957839).
     */
    public static class StatusText extends TextView {
        private String address;
        private String status = "";

        public StatusText(Context context) {
            super(context);
        }

        /** @param address the proxy's "server:port", or null to show the status alone */
        public void setStatus(String address, String status) {
            this.address = address;
            this.status = status == null ? "" : status;
            setText(address == null ? this.status : address + " \u00b7 " + this.status); // fitted in onMeasure
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (address != null && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                // The check before the current proxy's status is a compound drawable: its room is not the text's.
                // 1dp to spare, so the text view's own ellipsis never takes the end of the status instead.
                final int available = MeasureSpec.getSize(widthMeasureSpec) - getCompoundPaddingLeft() - getCompoundPaddingRight() - AndroidUtilities.dp(1);
                final TextPaint paint = getPaint();
                final String tail = " \u00b7 " + status;
                CharSequence text = address + tail;
                if (available > 0 && paint.measureText(address + tail) > available) {
                    final float room = Math.max(0, available - paint.measureText(tail));
                    text = TextUtils.ellipsize(address, paint, room, TextUtils.TruncateAt.MIDDLE) + tail;
                }
                if (!TextUtils.equals(text, getText())) {
                    setText(text);
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }
}
