package org.telegram.ui.Cells;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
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
    private final TextView valueTextView;
    private final TextView pingView;
    private SharedConfig.ProxyInfo info;
    private Drawable checkDrawable;
    private boolean divider;
    private int colorKey = -1;
    private String addressPrefix; // "server:port · " under a name (PLAN §3.2: same names stay told apart)
    private static final int PING_SPACE = 92; // dp kept free for the ping at the row's end
    private int pingBackgroundColor; // the color of the ping's background drawable: a new one only when it changes
    private Drawable pinDrawable; // tinted again on a theme switch (R139)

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

        valueTextView = new TextView(context);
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

        setWillNotDraw(false);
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
        addressPrefix = named ? address(proxyInfo.settings) + " · " : null;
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
        if (current) {
            final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
            if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
                key = Theme.key_windowBackgroundWhiteBlueText6;
                valueTextView.setText(getString(R.string.Connected));
                showPing = info.ping != 0;
            } else {
                key = Theme.key_windowBackgroundWhiteGrayText2;
                valueTextView.setText(getString(R.string.Connecting));
            }
        } else if (info.checking) {
            key = Theme.key_windowBackgroundWhiteGrayText2;
            valueTextView.setText(getString(R.string.Checking));
        } else if (info.available) {
            key = Theme.key_windowBackgroundWhiteGreenText;
            valueTextView.setText(getString(R.string.Available));
            showPing = info.ping != 0;
        } else {
            key = Theme.key_text_RedRegular;
            valueTextView.setText(getString(R.string.Unavailable));
        }
        if (addressPrefix != null) {
            valueTextView.setText(addressPrefix + valueTextView.getText());
        }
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
}
