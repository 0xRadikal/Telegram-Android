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
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.utils.proxy.ProxySettings;

/**
 * Proxy Lists (PLAN §3.2, §3.3): a proxy of a list. Same layout and status texts as ProxyListActivity's own proxy
 * row (TextDetailProxyCell), so the two read alike on one screen; the title is the proxy's name when the list gives
 * one. Status follows the live ProxyInfo fields that the check scheduler sets.
 */
public class ProxyRowCell extends FrameLayout implements Theme.Colorable {

    private final TextView textView;
    private final TextView valueTextView;
    private SharedConfig.ProxyInfo info;
    private Drawable checkDrawable;
    private boolean divider;
    private int colorKey = -1;

    public ProxyRowCell(Context context) {
        super(context);

        textView = new TextView(context);
        ThemeBind.textColor(textView, Theme.key_windowBackgroundWhiteBlackText);
        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        textView.setSingleLine(true);
        textView.setEllipsize(TextUtils.TruncateAt.END);
        textView.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
        addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 21, 10, 21, 0));

        valueTextView = new TextView(context);
        valueTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        valueTextView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        valueTextView.setSingleLine(true);
        valueTextView.setCompoundDrawablePadding(AndroidUtilities.dp(6));
        valueTextView.setEllipsize(TextUtils.TruncateAt.END);
        addView(valueTextView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 21, 35, 21, 0));

        setWillNotDraw(false);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(64) + (divider ? 1 : 0), MeasureSpec.EXACTLY));
    }

    /** @param name the list's name for this proxy, or null for its address */
    public void setProxy(SharedConfig.ProxyInfo proxyInfo, String name, boolean divider) {
        info = proxyInfo;
        this.divider = divider;
        textView.setText(!TextUtils.isEmpty(name) ? name : address(proxyInfo.settings));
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
        if (current) {
            final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
            if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
                key = Theme.key_windowBackgroundWhiteBlueText6;
                valueTextView.setText(info.ping != 0
                        ? getString(R.string.Connected) + ", " + LocaleController.formatString(R.string.Ping, info.ping)
                        : getString(R.string.Connected));
            } else {
                key = Theme.key_windowBackgroundWhiteGrayText2;
                valueTextView.setText(getString(R.string.Connecting));
            }
        } else if (info.checking) {
            key = Theme.key_windowBackgroundWhiteGrayText2;
            valueTextView.setText(getString(R.string.Checking));
        } else if (info.available) {
            key = Theme.key_windowBackgroundWhiteGreenText;
            valueTextView.setText(info.ping != 0
                    ? getString(R.string.Available) + ", " + LocaleController.formatString(R.string.Ping, info.ping)
                    : getString(R.string.Available));
        } else {
            key = Theme.key_text_RedRegular;
            valueTextView.setText(getString(R.string.Unavailable));
        }
        colorKey = key;
        applyColor(current);
    }

    private void applyColor(boolean current) {
        final int color = Theme.getColor(colorKey);
        valueTextView.setTextColor(color);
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

    @Override
    public void updateColors() {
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
