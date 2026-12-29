/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.ProxyCheckScheduler;
import org.telegram.messenger.ProxyListsController;
import org.telegram.messenger.ProxyListsStore;
import org.telegram.messenger.ProxyRotationController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.utils.proxy.lists.CheckQueue;
import org.telegram.utils.proxy.lists.ListMerger;
import org.telegram.utils.proxy.lists.ListsState;
import org.telegram.utils.proxy.lists.ProxyListLink;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.NotificationsCheckCell;
import org.telegram.ui.Cells.ProxyRowCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ColoredImageSpan;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ProxyAutoTestMenu;
import org.telegram.ui.Components.ProxyDnsMenu;
import org.telegram.ui.Components.ProxyRowMenu;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.RecyclerPagerView;
import org.telegram.ui.Components.SiblingRecyclerPagerLayout;
import org.telegram.ui.Components.ViewPagerFixed;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.blur3.utils.Blur3Utils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import me.vkryl.android.animator.BoolAnimator;

public class ProxyListActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {
    private final static boolean IS_PROXY_ROTATION_AVAILABLE = true;
    private static final int MENU_DELETE = 0;
    private static final int MENU_SHARE = 1;
    // Proxy Lists, round 13: the selection of any tab. Add to List and Check Now are in the "more" menu (MENU_MORE).
    private static final int MENU_SAVE = 3, MENU_COPY = 4, MENU_MORE = 5;

    private ListAdapter listAdapter;
    private RecyclerListView listView;
    @SuppressWarnings("FieldCanBeLocal")
    private LinearLayoutManager layoutManager;

    private int currentConnectionState;

    private boolean useProxySettings;

    // Proxy Lists (M4, REVIEW R125): the rows above the tabs (listView, commonAdapter) and My Proxies (listAdapter,
    // on its own page) are counted apart.
    private CommonAdapter commonAdapter;
    private int commonRowCount;
    private int boundaryRow;

    private int rowCount;
    @Keep
    private int useProxyRow;
    private int useProxyShadowRow;
    private int connectionsHeaderRow;
    private int proxyStartRow;
    private int proxyEndRow;
    @Keep
    private int proxyAddRow;
    private int proxyShadowRow;
    private int rotationRow;           // Proxy Lists (round 12): one row, its timeout and "Prefer the fastest" in a menu
    private int autoTestRow;           // Proxy Lists (R258)
    private int dnsRow;                // Proxy Lists (R235): there if a proxy has a name instead of an address
    private int deleteAllRow;
    private int removeUnavailableRow;  // Proxy Lists (round 16, H4): "Remove N Unavailable Proxies", above Delete All
    private int myUnavailableShown;
    private boolean myUnavailableUpdatePending;
    private final Runnable myUnavailableUpdate = () -> {
        myUnavailableUpdatePending = false;
        refreshMyUnavailable();
    };
    private int addListShadowRow;
    private int addListRow;
    private int createListRow;
    private int addListInfoRow;

    private ItemTouchHelper itemTouchHelper;
    private ActionBarMenuItem shareMenuItem;
    private ActionBarMenuItem deleteMenuItem;
    private ActionBarMenuItem saveMenuItem;
    private ActionBarMenuItem moreMenuItem;
    /** Round 13: the tab the selection belongs to (My Proxies, or a list's id); null when nothing is selected. */
    private String selectionOwner;
    /** A list's tab: its rows, its selection, and a tap that connects as on My Proxies. */
    private final ProxyListPage.Delegate pageDelegate = new ProxyListPage.Delegate() {
        @Override
        public void connectTo(SharedConfig.ProxyInfo info) {
            ProxyListActivity.this.connectTo(info);
        }

        @Override
        public boolean isSelecting(String listId) {
            return ProxyListActivity.this.isSelecting(listId);
        }

        @Override
        public boolean isSelected(SharedConfig.ProxyInfo info) {
            return selectedItems.contains(info);
        }

        @Override
        public void toggleSelected(String listId, SharedConfig.ProxyInfo info) {
            toggleSelection(listId, info);
        }
    };

    private List<SharedConfig.ProxyInfo> selectedItems = new ArrayList<>();
    private List<SharedConfig.ProxyInfo> proxyList = new ArrayList<>();
    private boolean wasCheckedAllList;

    // Proxy Lists (M4, REVIEW R125): with lists, the screen has tabs, the way Telegram's own Storage Usage and gift
    // collections do: My Proxies, one tab per list, then "+ New List". The rows above the tabs (Use Proxy, Auto-switch)
    // scroll away and the tabs stay under the header. Without lists there are no tabs, and My Proxies sits under those
    // rows as before. Pages are not re-sorted while checks run or the list moves (R21).
    private static final int PAGE_MY = 0, PAGE_LIST = 1;
    private static final int TAB_MY = -2, TAB_NEW = -1;
    private SiblingRecyclerPagerLayout scrollCoordinator;
    private RecyclerPagerView viewPager;
    private ViewPagerFixed.TabsView tabsView;
    private FrameLayout tabsContainer;
    private Drawable tabsGlass;
    private View listTopOverlay;
    private BoolAnimator tabsPinnedAnimator;
    private MyProxiesPage myPage;
    private final ArrayList<String> pageLists = new ArrayList<>(); // the list of page i + 1
    private final HashMap<String, Integer> tabIds = new HashMap<>();
    private int nextTabId = 1;
    private boolean hasLists;
    private boolean listResortPending;
    /** Round 13: an answer came since My Proxies was last sorted that its order should follow (not a "Check Now"). */
    private boolean myOrderStale;
    private boolean tabsRefreshPending;
    private final String initialListId;
    private final java.util.WeakHashMap<View, Integer> pageThemes = new java.util.WeakHashMap<>();

    public class TextDetailProxyCell extends FrameLayout implements Theme.Colorable, ItemOptions.ScrimView {

        @Override
        public void updateColors() {
            try {
                if (valueTextView != null && valueTextView.getTag() instanceof Integer) {
                    final int newColor = Theme.getColor((Integer) valueTextView.getTag());
                    if (newColor == color) {
                        return;
                    }
                    color = newColor;
                    valueTextView.setTextColor(color);
                    applyPingColor();
                    if (checkDrawable != null) {
                        checkDrawable.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.MULTIPLY));
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }

        // Proxy Lists (REVIEW R138): the ping stands apart at the row's end, before the info button, as on a list's tab
        // (ProxyRowCell); the texts keep room for it, so a row does not reflow when a ping comes or goes.
        private static final int TEXT_END = 130; // dp: the info button (56) and the ping
        private TextView pingView;
        private int pingBackgroundColor;

        private TextView textView;
        private ProxyRowCell.StatusText valueTextView; // round 15: the status stays whole, the address gives way
        private ImageView checkImageView;
        private SharedConfig.ProxyInfo currentInfo;
        private Drawable checkDrawable;

        private CheckBox2 checkBox;
        private boolean isSelected;
        private boolean isSelectionEnabled;
        private String shownAddress; // Proxy Lists (H1): "server:port" before the status, under the proxy's name

        private int color;

        public TextDetailProxyCell(Context context) {
            super(context);

            textView = new TextView(context);
            ThemeBind.textColor(textView, Theme.key_windowBackgroundWhiteBlackText);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            textView.setLines(1);
            textView.setMaxLines(1);
            textView.setSingleLine(true);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
            addView(textView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, (LocaleController.isRTL ? TEXT_END : 21), 10, (LocaleController.isRTL ? 21 : TEXT_END), 0));

            valueTextView = new ProxyRowCell.StatusText(context);
            valueTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            valueTextView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            valueTextView.setLines(1);
            valueTextView.setMaxLines(1);
            valueTextView.setSingleLine(true);
            valueTextView.setCompoundDrawablePadding(AndroidUtilities.dp(6));
            valueTextView.setEllipsize(TextUtils.TruncateAt.END);
            valueTextView.setPadding(0, 0, 0, 0);
            addView(valueTextView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, (LocaleController.isRTL ? TEXT_END : 21), 35, (LocaleController.isRTL ? 21 : TEXT_END), 0));

            pingView = new TextView(context);
            pingView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            pingView.setTypeface(AndroidUtilities.bold());
            pingView.setSingleLine(true);
            pingView.setGravity(Gravity.CENTER);
            pingView.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
            pingView.setVisibility(GONE);
            addView(pingView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 56, 0, 56, 0));

            checkImageView = new ImageView(context);
            checkImageView.setImageResource(R.drawable.msg_info);
            ThemeBind.colorFilter(checkImageView, Theme.key_windowBackgroundWhiteGrayText3, PorterDuff.Mode.MULTIPLY);
            checkImageView.setScaleType(ImageView.ScaleType.CENTER);
            checkImageView.setContentDescription(getString(R.string.Edit));
            addView(checkImageView, LayoutHelper.createFrame(48, 48, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.TOP, 8, 8, 8, 0));
            checkImageView.setOnClickListener(v -> presentFragment(new ProxySettingsActivity(currentInfo)));

            checkBox = new CheckBox2(context, 21);
            checkBox.setColor(Theme.key_checkbox, Theme.key_radioBackground, Theme.key_checkboxCheck);
            checkBox.setDrawBackgroundAsArc(14);
            checkBox.setVisibility(GONE);
            addView(checkBox, LayoutHelper.createFrame(24, 24, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 16, 0, 8, 0));

            setWillNotDraw(false);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(64) + 1, MeasureSpec.EXACTLY));
        }

        public void setProxy(SharedConfig.ProxyInfo proxyInfo) {
            final String address = proxyInfo.settings.getType() == ProxySettings.Type.WEB
                    ? proxyInfo.settings.getAddress() + " (WEB)"
                    : proxyInfo.settings.getAddress() + ":" + proxyInfo.settings.getPort();
            // Proxy Lists (H1, PLAN §3.2): a proxy's name (from its link, or Rename) above its address.
            final String name = ProxyListsController.displayName(proxyInfo, null);
            textView.setText(name != null ? name : address);
            shownAddress = name != null ? address : null;
            currentInfo = proxyInfo;
            // Round 12: My Proxies has the row menu too, with Pin: a pinned proxy shows the pin after its name.
            Drawable pin = null;
            if (ProxyListsController.isPinned(proxyInfo)) {
                if (pinDrawable == null) {
                    final Drawable d = getResources().getDrawable(R.drawable.msg_pin_mini);
                    pinDrawable = d != null ? d.mutate() : null;
                }
                pin = pinDrawable;
                if (pin != null) {
                    pin.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
                }
            }
            textView.setCompoundDrawablePadding(AndroidUtilities.dp(4));
            textView.setCompoundDrawablesWithIntrinsicBounds(LocaleController.isRTL ? pin : null, null, LocaleController.isRTL ? null : pin, null);
        }

        private Drawable pinDrawable;

        public void updateStatus() {
            int colorKey;
            boolean showPing = false;
            final String status;
            if (SharedConfig.currentProxy == currentInfo && useProxySettings) {
                if (currentConnectionState == ConnectionsManager.ConnectionStateConnected || currentConnectionState == ConnectionsManager.ConnectionStateUpdating) {
                    colorKey = Theme.key_windowBackgroundWhiteBlueText6;
                    status = getString(R.string.Connected);
                    showPing = currentInfo.ping != 0 && !currentInfo.checking; // round 14: no old ping while checked
                    if (!currentInfo.checking && !currentInfo.available) {
                        currentInfo.availableCheckTime = 0;
                    }
                } else {
                    colorKey = Theme.key_windowBackgroundWhiteGrayText2;
                    status = getString(R.string.Connecting);
                }
            } else {
                if (currentInfo.checking) {
                    status = getString(R.string.Checking);
                    colorKey = Theme.key_windowBackgroundWhiteGrayText2;
                } else if (currentInfo.available && ProxyCheckScheduler.getInstance().isDropping(currentInfo)) {
                    status = getString(R.string.ProxyListUnstable); // it answers, and its connection does not last
                    showPing = currentInfo.ping != 0;
                    colorKey = Theme.key_windowBackgroundWhiteGrayText2;
                } else if (currentInfo.available) {
                    status = getString(R.string.Available);
                    showPing = currentInfo.ping != 0;
                    colorKey = Theme.key_windowBackgroundWhiteGreenText;
                } else if (ProxyCheckScheduler.getInstance().isUntested(currentInfo)) {
                    status = getString(R.string.ProxyListNotTested);
                    colorKey = Theme.key_windowBackgroundWhiteGrayText2;
                } else {
                    status = getString(R.string.Unavailable);
                    colorKey = Theme.key_text_RedRegular;
                }
            }
            valueTextView.setStatus(shownAddress, status);
            if (showPing) {
                pingView.setText(LocaleController.formatString(R.string.ProxyListPingMs, currentInfo.ping));
                pingView.setContentDescription(LocaleController.formatString("Ping", R.string.Ping, currentInfo.ping));
            }
            pingView.setVisibility(showPing ? VISIBLE : GONE);
            color = Theme.getColor(colorKey);
            valueTextView.setTag(colorKey);
            valueTextView.setTextColor(color);
            applyPingColor();
            if (checkDrawable != null) {
                checkDrawable.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.MULTIPLY));
            }
        }

        private void applyPingColor() {
            pingView.setTextColor(color);
            if (pingView.getBackground() == null || pingBackgroundColor != color) {
                pingBackgroundColor = color;
                pingView.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(9), Theme.multAlpha(color, .12f)));
            }
        }

        public void setSelectionEnabled(boolean enabled, boolean animated) {
            if (isSelectionEnabled == enabled && animated) {
                return;
            }
            isSelectionEnabled = enabled;

            float fromX = 0, toX = LocaleController.isRTL ? -AndroidUtilities.dp(32) : AndroidUtilities.dp(32);
            if (!animated) {
                float x = enabled ? toX : fromX;
                textView.setTranslationX(x);
                valueTextView.setTranslationX(x);
                checkImageView.setTranslationX(x);
                pingView.setTranslationX(x);
                checkBox.setTranslationX((LocaleController.isRTL ? AndroidUtilities.dp(32) : -AndroidUtilities.dp(32)) + x);
                checkImageView.setVisibility(enabled ? GONE : VISIBLE);
                checkImageView.setAlpha(1f);
                checkImageView.setScaleX(1f);
                checkImageView.setScaleY(1f);
                checkBox.setVisibility(enabled ? VISIBLE : GONE);
                checkBox.setAlpha(1f);
                checkBox.setScaleX(1f);
                checkBox.setScaleY(1f);
            } else {
                ValueAnimator animator = ValueAnimator.ofFloat(enabled ? 0 : 1, enabled ? 1 : 0).setDuration(200);
                animator.setInterpolator(CubicBezierInterpolator.DEFAULT);
                animator.addUpdateListener(animation -> {
                    float val = (float) animation.getAnimatedValue();
                    float x = AndroidUtilities.lerp(fromX, toX, val);
                    textView.setTranslationX(x);
                    valueTextView.setTranslationX(x);
                    checkImageView.setTranslationX(x);
                    pingView.setTranslationX(x);
                    checkBox.setTranslationX((LocaleController.isRTL ? AndroidUtilities.dp(32) : -AndroidUtilities.dp(32)) + x);

                    float scale = 0.5f + val * 0.5f;
                    checkBox.setScaleX(scale);
                    checkBox.setScaleY(scale);
                    checkBox.setAlpha(val);

                    scale = 0.5f + (1f - val) * 0.5f;
                    checkImageView.setScaleX(scale);
                    checkImageView.setScaleY(scale);
                    checkImageView.setAlpha(1f - val);
                });
                animator.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationStart(Animator animation) {
                        if (enabled) {
                            checkBox.setAlpha(0f);
                            checkBox.setVisibility(VISIBLE);
                        } else {
                            checkImageView.setAlpha(0f);
                            checkImageView.setVisibility(VISIBLE);
                        }
                    }

                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (enabled) {
                            checkImageView.setVisibility(GONE);
                        } else {
                            checkBox.setVisibility(GONE);
                        }
                    }
                });
                animator.start();
            }
        }

        public void setItemSelected(boolean selected, boolean animated) {
            if (selected == isSelected && animated) {
                return;
            }
            isSelected = selected;
            checkBox.setChecked(selected, animated);
        }

        public void setChecked(boolean checked) {
            if (checked) {
                if (checkDrawable == null) {
                    checkDrawable = getResources().getDrawable(R.drawable.proxy_check).mutate();
                }
                if (checkDrawable != null) {
                    checkDrawable.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.MULTIPLY));
                }
                if (LocaleController.isRTL) {
                    valueTextView.setCompoundDrawablesWithIntrinsicBounds(null, null, checkDrawable, null);
                } else {
                    valueTextView.setCompoundDrawablesWithIntrinsicBounds(checkDrawable, null, null, null);
                }
            } else {
                valueTextView.setCompoundDrawablesWithIntrinsicBounds(null, null, null, null);
            }
        }

        public void setValue(CharSequence value) {
            valueTextView.setStatus(null, value == null ? null : value.toString());
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            updateStatus();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawLine(LocaleController.isRTL ? 0 : AndroidUtilities.dp(20), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(20) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
        }
    }

    public ProxyListActivity() {
        this(null);
    }

    /** @param listId Proxy Lists (R125): the list whose tab is shown first (the add sheet's Open List), or null */
    public ProxyListActivity(String listId) {
        super();
        initialListId = listId;
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();

        SharedConfig.loadProxyList();
        currentConnectionState = ConnectionsManager.getInstance(currentAccount).getConnectionState();

        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxyChangedByRotation);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxyCheckDone);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxyChecksStarted);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxyListsUpdated);
        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.didUpdateConnectionState);

        final SharedPreferences preferences = MessagesController.getGlobalMainSettings();
        useProxySettings = preferences.getBoolean("proxy_enabled", false) && !SharedConfig.proxyList.isEmpty();

        collectPages();
        updateRows(true);

        return true;
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyChangedByRotation);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyCheckDone);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyChecksStarted);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyListsUpdated);
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.didUpdateConnectionState);
        ProxyCheckScheduler.getInstance().onScreenClosed();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        simpleActionBar.setBackButtonDrawable(new BackDrawable(false));
        simpleActionBar.setTitle(getString(R.string.ProxySettings));
        if (parentLayout != null && parentLayout.isLayersLayout()) {
            simpleActionBar.setOccupyStatusBar(false);
        }
        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        listAdapter = new ListAdapter(context);
        commonAdapter = new CommonAdapter(context);

        // Proxy Lists (R125): the layout of Telegram's own Storage Usage and Stars screens. The rows above the tabs are
        // a list of their own; each tab is a page with its own list; the tabs pin under the header.
        scrollCoordinator = new SiblingRecyclerPagerLayout(context);
        scrollCoordinator.setCommonInsetsManagedExternally(true);
        scrollCoordinator.setGeometry(new SiblingRecyclerPagerLayout.Geometry() {
            @Override
            public float tabsPinnedTop(SiblingRecyclerPagerLayout parent) {
                // the glass of the tabs (inset by 9.66dp) 7dp under the header's buttons, as on Telegram's own screens
                return Math.max(0, BaseFragmentSimpleGlass.getPillGlassTop(glassTopInset()) - dp(9.66f));
            }

            @Override
            public int pageBottomInset(SiblingRecyclerPagerLayout parent) {
                return mSystemInsets.bottom;
            }

            @Override
            public void onTabsPinnedChanged(boolean pinned) {
                if (tabsPinnedAnimator != null) {
                    tabsPinnedAnimator.setValue(pinned && hasLists, true);
                }
            }
        });
        fragmentView = scrollCoordinator;
        ThemeBind.backgroundColor(scrollCoordinator, Theme.key_windowBackgroundGray);

        listView = new RecyclerListView(context);
        listView.setSections();
        listView.setCaptureSectionsDecoratorAllowed(true);
        ((DefaultItemAnimator) listView.getItemAnimator()).setDelayAnimations(false);
        ((DefaultItemAnimator) listView.getItemAnimator()).setTranslationInterpolator(CubicBezierInterpolator.DEFAULT);
        listView.setVerticalScrollBarEnabled(false);
        listView.setClipToPadding(false);
        listView.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        listView.setLayoutManager(layoutManager = scrollCoordinator.createCommonLayoutManager(context));
        scrollCoordinator.setCommonRecyclerView(listView, () -> boundaryRow);
        listView.setAdapter(commonAdapter);
        listView.setOnItemClickListener((view, position, x, y) -> {
            if (position == useProxyRow) {
                SharedConfig.ProxyInfo pickedFromLists = null;
                if (SharedConfig.currentProxy == null) {
                    // Proxy Lists (REVIEW R131): with lists, My Proxies can be empty while the lists hold proxies. The
                    // best one known is used then, not the screen for typing in a proxy by hand.
                    final SharedConfig.ProxyInfo first = !proxyList.isEmpty() ? proxyList.get(0) : bestOfAllProxies();
                    if (first != null) {
                        SharedConfig.currentProxy = first;
                        if (proxyList.isEmpty()) {
                            pickedFromLists = first;
                        }

                        if (!useProxySettings) {
                            SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
                            SharedConfig.currentProxy.settings.toSharedPreferences(editor);
                            editor.commit();
                        }
                    } else {
                        presentFragment(new ProxySettingsActivity());
                        return;
                    }
                }
                useProxySettings = !useProxySettings;
                updateRows(true);

                SharedPreferences preferences = MessagesController.getGlobalMainSettings();

                TextCheckCell textCheckCell = (TextCheckCell) view;
                textCheckCell.setChecked(useProxySettings);

                SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
                editor.putBoolean("proxy_enabled", useProxySettings);
                editor.commit();

                ConnectionsManager.setProxySettings(useProxySettings, SharedConfig.currentProxy.settings);
                NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                NotificationCenter.getGlobalInstance().addWeakObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);

                updateProxyCells();
                if (pickedFromLists != null) {
                    // R131: the proxy picked is in a list, not in (empty) My Proxies: its list's tab shows which one,
                    // as the screen opens on the tab of the proxy in use.
                    final String listId = listOfProxy(pickedFromLists);
                    if (listId != null) {
                        selectList(listId);
                    }
                }
            } else if (position == rotationRow) {
                // Round 12 (the owner: "this part is crowded and long"): the switch turns it on or off; the rest of
                // the row opens its options (as Telegram's notification rows: NotificationsSettingsActivity).
                final boolean onSwitch = LocaleController.isRTL ? x <= dp(76) : x >= view.getMeasuredWidth() - dp(76);
                if (onSwitch) {
                    SharedConfig.proxyRotationEnabled = !SharedConfig.proxyRotationEnabled;
                    SharedConfig.saveConfig();
                    ProxyRotationController.onSettingsChanged();
                    bindAutoSwitch((NotificationsCheckCell) view, true);
                } else {
                    showAutoSwitchOptions(view);
                }
            } else if (position == autoTestRow) {
                ProxyAutoTestMenu.show(this, view, () -> {
                    if (autoTestRow != -1) { // a list's update may have taken the last proxies, while the menu was open
                        commonAdapter.notifyItemChanged(autoTestRow);
                    }
                    if (listAdapter != null) {
                        listAdapter.notifyDataSetChanged(); // the rows on screen ask first
                    }
                    forEachListPage(ProxyListPage::onResume);
                    checkProxyList();
                });
            } else if (position == dnsRow) {
                ProxyDnsMenu.show(this, view, () -> {
                    if (dnsRow != -1) { // a list's update may have taken the last proxy that needs it, while a dialog was open
                        commonAdapter.notifyItemChanged(dnsRow);
                    }
                });
            }
        });

        viewPager = new RecyclerPagerView(context, getResourceProvider(), scrollCoordinator) {
            @Override
            protected void onItemSelected(View currentPage, View oldPage, int position, int oldPosition) {
                super.onItemSelected(currentPage, oldPage, position, oldPosition);
                if (position != oldPosition) {
                    clearSelection(); // round 13: a selection belongs to one tab
                    listInFront(position);
                }
            }

            @Override
            protected void addMoreTabs() {
                if (ProxyListActivity.this.tabsView != null && hasLists) {
                    ProxyListActivity.this.tabsView.addTab(TAB_NEW, newListTabText()); // as gift collections' "+ New Collection"
                }
            }
        };
        viewPager.setAdapter(new PagesAdapter(context));
        tabsContainer = new FrameLayout(context);
        tabsView = viewPager.createTabsView(true, ViewPagerFixed.SELECTOR_TYPE_BUBBLE_STYLE);
        tabsContainer.addView(tabsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP));
        tabsView.setPreTabClick((id, position) -> {
            if (id == TAB_NEW) {
                showNewListMenu();
                return true;
            }
            return false;
        });
        tabsView.setOnTabLongClick(this::onTabLongClick);
        // R142: tabs that do not fit fade out at the edges, rather than being cut off by the glass (owner's phone)
        tabsView.getTabsContainer().setHorizontalFadingEdgeEnabled(true);
        tabsView.getTabsContainer().setFadingEdgeLength(dp(24));
        // Round 15 (the owner's phone: a long list name ran out of the strip's box). Telegram's tab list lets tabs draw
        // into its 7dp end padding (clipToPadding false), where the fade does not reach, and the glass is drawn 9.66dp
        // in from the container, whose padding is 4dp: so the last 5.66dp of the list were outside the glass, at full
        // strength. Clipped at its padding, a tab ends 1.34dp inside the glass, where the fade is at its faintest; the
        // selected tab's bubble (drawn by TabsView itself) is clipped to the glass as well.
        tabsView.getTabsContainer().setClipToPadding(true);
        tabsView.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            final int inset = dp(9.66f) - dp(4);
            final int width = right - left;
            v.setClipBounds(width > 2 * inset ? new android.graphics.Rect(inset, 0, width - inset, bottom - top) : null);
        });
        viewPager.fillTabs(false); // again: "+ New List" needs tabsView set

        scrollCoordinator.setPager(viewPager, ProxyListActivity::pageList);
        scrollCoordinator.setTabs(tabsContainer, LayoutHelper.WRAP_CONTENT);
        tabsContainer.setLayoutParams(LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, -4, 0, -4, 0));

        // The glass of the header and of the tabs, as on Telegram's Bot Stars screen.
        getBaseSimpleGlass().setViews(scrollCoordinator, listView, simpleActionBar, getResourceProvider());
        simpleActionBar.setBackground(null);
        listTopOverlay = new View(context);
        scrollCoordinator.addView(listTopOverlay, scrollCoordinator.indexOfChild(tabsContainer), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.TOP));
        listTopOverlay.setBackground(getBaseSimpleGlass().createActionBarFadeDrawable(listTopOverlay));
        tabsPinnedAnimator = new BoolAnimator(0, (id, factor, fraction, callee) -> updateTopOverlayTranslation(), CubicBezierInterpolator.EASE_OUT_QUINT, 380);
        tabsPinnedAnimator.setValue(hasLists && scrollCoordinator.areTabsPinned(), false);
        getBaseSimpleGlass().setClipView(scrollCoordinator);
        glassEngine.addScrolledView(viewPager);
        final SiblingRecyclerPagerLayout.ScrollCapture capture = (canvas, bounds, view) -> {
            final RecyclerListView recycler = (RecyclerListView) view;
            Blur3Utils.captureRelativeParent(recycler, canvas, bounds, recycler, scrollCoordinator);
        };
        getBaseSimpleGlass().setCapture((canvas, bounds) -> scrollCoordinator.captureScrollingContent(canvas, bounds, capture));
        tabsGlass = getBaseSimpleGlass().factory.create(tabsContainer)
                .setColorProvider(BlurredBackgroundProviderImpl.simpleActionBar(getResourceProvider()))
                .setPadding(dp(9.66f))
                .setRadius(dp(18));
        updateTabsShown();
        applyScrollInsets();

        final int initial = initialPage();
        if (initial > 0) {
            viewPager.setPosition(initial);
            // M5: ViewPagerFixed.setPosition scrolls the tab strip to its first tab (TabsView.selectTab(0, initial, 1)),
            // so a list opened from outside (a chat's Proxy List card, a list link) had its tab out of view when the
            // tabs did not all fit. The strip starts at the page shown, as selectList does (R130).
            tabsView.selectTab(initial, initial, 0f);
        }

        SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
        // Round 13: the selection of every tab (My Proxies, and since round 13 each list): Save to My Proxies (in a
        // list), Copy, Share and Delete; Check Now and Add to List in the "more" menu.
        saveMenuItem = actionMode.addItemWithWidth(MENU_SAVE, R.drawable.msg_saved, AndroidUtilities.dp(50));
        saveMenuItem.setContentDescription(getString(R.string.ProxyListSaveToMy));
        actionMode.addItemWithWidth(MENU_COPY, R.drawable.msg_copy, AndroidUtilities.dp(50)).setContentDescription(getString(R.string.CopyLink));
        shareMenuItem = actionMode.addItemWithWidth(MENU_SHARE, R.drawable.msg_share, AndroidUtilities.dp(50));
        shareMenuItem.setContentDescription(getString(R.string.StickersShare));
        deleteMenuItem = actionMode.addItemWithWidth(MENU_DELETE, R.drawable.msg_delete, AndroidUtilities.dp(50));
        deleteMenuItem.setContentDescription(getString(R.string.Delete));
        moreMenuItem = actionMode.addItemWithWidth(MENU_MORE, R.drawable.ic_ab_other, AndroidUtilities.dp(50));
        moreMenuItem.setContentDescription(getString(R.string.AccDescrMoreOptions));

        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    if (selectedItems.isEmpty()) {
                        finishFragment();
                    } else {
                        clearSelection();
                    }
                    return;
                }
                final List<SharedConfig.ProxyInfo> chosen = new ArrayList<>(selectedItems);
                if (chosen.isEmpty()) {
                    return;
                }
                final String owner = selectionOwner;
                switch (id) {
                    case MENU_SAVE:
                        saveSelected(chosen);
                        break;
                    case MENU_COPY:
                        copySelected(chosen, owner);
                        break;
                    case MENU_SHARE:
                        shareSelected(chosen, owner);
                        break;
                    case MENU_DELETE:
                        deleteSelected(chosen);
                        break;
                    case MENU_MORE:
                        showSelectionMore(chosen, owner);
                        break;
                }
            }
        });

        return fragmentView;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (!selectedItems.isEmpty()) {
            if (invoked) clearSelection();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    // ------------------------------------------------------------------ Proxy Lists: tabs and pages (REVIEW R125)

    /** My Proxies' page: Telegram's own proxy rows, with their selection mode. */
    private class MyProxiesPage extends FrameLayout {
        final RecyclerListView list;

        MyProxiesPage(Context context) {
            super(context);
            setClipChildren(false);
            setClipToPadding(false);
            list = new RecyclerListView(context);
            list.setSections();
            list.setCaptureSectionsDecoratorAllowed(true);
            ((DefaultItemAnimator) list.getItemAnimator()).setDelayAnimations(false);
            ((DefaultItemAnimator) list.getItemAnimator()).setTranslationInterpolator(CubicBezierInterpolator.DEFAULT);
            list.setVerticalScrollBarEnabled(false);
            list.setClipToPadding(false);
            list.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
            list.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
            list.setAdapter(listAdapter);
            addView(list, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            list.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE && listResortPending) {
                        scheduleResort();
                    }
                }
            });
            list.setOnItemClickListener((view, position) -> onMyRowClick(view, position));
            list.setOnItemLongClickListener((view, position) -> {
                if (position >= proxyStartRow && position < proxyEndRow) {
                    if (!selectedItems.isEmpty()) {
                        listAdapter.toggleSelected(position);
                        return true;
                    }
                    // Round 12 (the owner: "you can't delete a proxy"): the menu the lists' rows have, with Delete;
                    // Select starts Telegram's own selection mode.
                    final SharedConfig.ProxyInfo info = proxyList.get(position - proxyStartRow);
                    ProxyRowMenu.show(ProxyListActivity.this, view, info, ListMerger.MY_PROXIES, () -> {
                        if (SharedConfig.proxyList.contains(info)) {
                            connectTo(info);
                        }
                    }, () -> {
                        if (ProxyListsController.isPinned(info)) {
                            list.smoothScrollToPosition(0);
                        }
                    }, () -> {
                        final int index = proxyList.indexOf(info);
                        if (index >= 0 && selectedItems.isEmpty()) {
                            listAdapter.toggleSelected(proxyStartRow + index);
                        }
                    });
                    return true;
                }
                return false;
            });
        }
    }

    private void onMyRowClick(View view, int position) {
        if (position >= proxyStartRow && position < proxyEndRow) {
            if (!selectedItems.isEmpty()) {
                listAdapter.toggleSelected(position);
                return;
            }
            connectTo(proxyList.get(position - proxyStartRow));
        } else if (position == proxyAddRow) {
            ProxyRowMenu.showAddProxy(this, view, ListMerger.MY_PROXIES); // R141: by hand, or links pasted at once
        } else if (position == deleteAllRow) {
            AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
            builder.setMessage(getString(R.string.DeleteAllProxiesConfirm));
            builder.setNegativeButton(getString(R.string.Cancel), null);
            builder.setTitle(getString(R.string.DeleteProxyTitle));
            builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                for (SharedConfig.ProxyInfo info : proxyList) {
                    SharedConfig.deleteProxy(info);
                }
                // Proxy Lists (REVIEW R132): with lists this deletes My Proxies only; a list's proxy in use stays in
                // use, and so does the switch (deleteProxy turns the proxy off only when it deletes the one in use).
                if (SharedConfig.currentProxy == null) {
                    useProxySettings = false;
                }
                NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                NotificationCenter.getGlobalInstance().addWeakObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                updateRows(true);
                if (listAdapter != null) {
                    commonAdapter.notifyItemChanged(useProxyRow, ListAdapter.PAYLOAD_CHECKED_CHANGED);
                    listAdapter.clearSelected();
                }
                refreshTabs();
                forEachListPage(ProxyListPage::rebuild); // a deleted proxy may be in a list of one's own too
            });
            AlertDialog dialog = builder.create();
            showDialog(dialog);
            TextView button = (TextView) dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (button != null) {
                ThemeBind.textColor(button, Theme.key_text_RedBold);
            }
        } else if (position == removeUnavailableRow) {
            ProxyRowMenu.confirmRemoveUnavailable(this, ListMerger.MY_PROXIES); // round 16 (H4)
        } else if (position == addListRow) {
            showAddListLinkDialog();
        } else if (position == createListRow) {
            ProxyRowMenu.askNewList(this, l -> selectList(l.id));
        }
    }

    private RecyclerListView myList() {
        return myPage != null ? myPage.list : null;
    }

    private static RecyclerView pageList(View page) {
        if (page instanceof ProxyListPage) {
            return ((ProxyListPage) page).getListView();
        }
        return ((MyProxiesPage) page).list;
    }

    private void forEachListPage(Utilities.Callback<ProxyListPage> action) {
        if (viewPager == null) {
            return;
        }
        for (View page : viewPager.getViewPages()) {
            if (page instanceof ProxyListPage) {
                action.run((ProxyListPage) page);
            }
        }
    }

    private class PagesAdapter extends ViewPagerFixed.Adapter {
        private final Context context;

        PagesAdapter(Context context) {
            this.context = context;
        }

        @Override
        public int getItemCount() {
            return 1 + pageLists.size();
        }

        @Override
        public int getItemViewType(int position) {
            return position == 0 ? PAGE_MY : PAGE_LIST;
        }

        @Override
        public View createView(int viewType) {
            final View page = viewType == PAGE_MY
                    ? new MyProxiesPage(context)
                    : new ProxyListPage(context, ProxyListActivity.this, pageDelegate);
            glassEngine.addScrolledView((RecyclerListView) pageList(page));
            pageThemes.put(page, ThemeBind.generation());
            return page;
        }

        @Override
        public void bindView(View view, int position, int viewType) {
            // A page the pager kept out of the view tree missed the theme switches since it was shown, as Telegram's
            // menu overlay says of its closed items (SimpleActionBarMenuOverlay); pages are also reused across lists.
            final int generation = ThemeBind.generation();
            final Integer seen = pageThemes.put(view, generation);
            if (seen != null && seen != generation) {
                ThemeBind.updateTree(view, true);
            }
            if (view instanceof MyProxiesPage) {
                myPage = (MyProxiesPage) view;
            } else if (view instanceof ProxyListPage && position > 0 && position - 1 < pageLists.size()) {
                ((ProxyListPage) view).bind(pageLists.get(position - 1));
            }
            viewPager.onPageBound(view); // the sibling pager sets the page's insets and starts it at its top
        }

        @Override
        public int getItemId(int position) {
            if (position == 0) {
                return TAB_MY;
            }
            final Integer id = tabIds.get(pageLists.get(position - 1));
            return id != null ? id : position;
        }

        @Override
        public boolean hasStableId() {
            return true;
        }

        @Override
        public CharSequence getItemTitle(int position) {
            if (position == 0) {
                return ProxyListPage.tabTitle(getString(R.string.ProxyListMyProxies), proxyList.size());
            }
            final ListsState.ListInfo l = ProxyListsStore.get().list(pageLists.get(position - 1));
            if (l == null) {
                return "";
            }
            return ProxyListPage.tabTitle(ProxyListsController.displayTitle(l), ProxyListsController.members(l.id).size());
        }
    }

    /** The lists, in the order they were added. @return whether a list was added or removed */
    private boolean collectPages() {
        final ArrayList<String> ids = new ArrayList<>();
        for (ListsState.ListInfo l : ProxyListsStore.get().lists) {
            if (!ListMerger.MY_PROXIES.equals(l.id)) {
                ids.add(l.id);
                if (!tabIds.containsKey(l.id)) {
                    tabIds.put(l.id, nextTabId++);
                }
            }
        }
        final boolean changed = !ids.equals(pageLists);
        pageLists.clear();
        pageLists.addAll(ids);
        hasLists = !pageLists.isEmpty();
        return changed;
    }

    /** The first tab: the asked list, else the one with the proxy in use, else My Proxies. */
    private int initialPage() {
        if (initialListId != null && pageLists.contains(initialListId)) {
            return pageLists.indexOf(initialListId) + 1;
        }
        final SharedConfig.ProxyInfo current = SharedConfig.currentProxy;
        if (!useProxySettings || current == null || proxyList.contains(current)) {
            return 0;
        }
        final String listId = listOfProxy(current);
        return listId != null ? pageLists.indexOf(listId) + 1 : 0;
    }

    /** The first list, in tab order, that holds the proxy; null if none does. */
    private String listOfProxy(SharedConfig.ProxyInfo info) {
        final String id = ProxyListsStore.identity(info.settings);
        for (String listId : pageLists) {
            if (ProxyListsStore.membership(id, listId) != null) {
                return listId;
            }
        }
        return null;
    }

    /** Tabs only with lists, as chat folders: without lists the screen is the one people know. */
    private void updateTabsShown() {
        if (tabsContainer == null) {
            return;
        }
        tabsView.setVisibility(hasLists ? View.VISIBLE : View.GONE);
        final int padding = hasLists ? dp(4) : 0;
        tabsContainer.setPadding(padding, padding, padding, padding);
        tabsContainer.setBackground(hasLists ? tabsGlass : null);
        if (tabsPinnedAnimator != null) {
            tabsPinnedAnimator.setValue(hasLists && scrollCoordinator.areTabsPinned(), false);
        }
        updateTopOverlayTranslation();
        scrollCoordinator.invalidateGeometry();
    }

    /** Names and counts on the tabs; not while a page is being dragged. */
    private void refreshTabs() {
        if (viewPager == null) {
            return;
        }
        if (viewPager.isTouch() || viewPager.isManualScrolling() || viewPager.checkTabsAnimationInProgress()) {
            if (!tabsRefreshPending) {
                tabsRefreshPending = true;
                AndroidUtilities.runOnUIThread(() -> {
                    tabsRefreshPending = false;
                    refreshTabs();
                }, 300);
            }
            return;
        }
        viewPager.fillTabs(false);
    }

    /**
     * A list was added, made or removed: the tabs and pages follow. The list on screen stays on screen; when it was
     * removed, its neighbour is shown.
     */
    private void syncPages(String shownListId, int shownPosition) {
        if (viewPager == null) {
            return;
        }
        viewPager.onTouchEvent(null); // a drag in progress ends
        updateTabsShown();
        viewPager.fillTabs(false);
        int target = shownListId == null ? 0 : pageLists.indexOf(shownListId) + 1;
        if (shownListId != null && target == 0) {
            target = Math.min(shownPosition, pageLists.size());
        }
        if (viewPager.getCurrentPosition() != target) {
            viewPager.setPosition(target);
        } else if (target > 0) {
            final View current = viewPager.getCurrentView();
            if (current instanceof ProxyListPage && !TextUtils.equals(((ProxyListPage) current).getListId(), pageLists.get(target - 1))) {
                ((ProxyListPage) current).bind(pageLists.get(target - 1));
                viewPager.onPageBound(current);
            }
            tabsView.selectTab(target, target, 0f);
        }
        listInFront(target);
    }

    /** Proxy Lists (R125): shows a list's tab, e.g. right after it was added or made from this screen. */
    public void selectList(String listId) {
        AndroidUtilities.runOnUIThread(() -> {
            final int index = pageLists.indexOf(listId);
            final Integer id = tabIds.get(listId);
            if (index < 0 || id == null || viewPager == null || tabsView == null || viewPager.getCurrentPosition() == index + 1) {
                return;
            }
            // REVIEW R130: a finger swipe between pages can leave the tabs "half-way" to the page it passed
            // (ViewPagerFixed keeps TabsView's manual-scrolling target unless the last progress is exactly 0 or 1),
            // and scrollToTab does not clear it: the highlight then stayed on that tab after the switch. The tabs
            // start from the page on screen.
            final int shown = viewPager.getCurrentPosition();
            tabsView.selectTab(shown, shown, 0f);
            tabsView.scrollToTab(id, index + 1);
        });
    }

    /** The proxy that answered fastest, else the first one (in its list's order), else null (R131). */
    private static SharedConfig.ProxyInfo bestOfAllProxies() {
        final SharedConfig.ProxyInfo fastest = ProxyCheckScheduler.getInstance().fastestOf(SharedConfig.proxyList);
        return fastest != null ? fastest : SharedConfig.proxyList.isEmpty() ? null : SharedConfig.proxyList.get(0);
    }

    private CharSequence newListTabText() {
        final SpannableStringBuilder sb = new SpannableStringBuilder("+ " + getString(R.string.ProxyListNewListTab));
        final ColoredImageSpan span = new ColoredImageSpan(R.drawable.poll_add_plus);
        span.spaceScaleX = .8f;
        sb.setSpan(span, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    /** "+ New List": a list by its link, or a list of one's own. */
    private void showNewListMenu() {
        View anchor = tabsView;
        final RecyclerListView tabs = tabsView.getTabsContainer();
        for (int i = 0; i < tabs.getChildCount(); i++) {
            final View child = tabs.getChildAt(i);
            if (child instanceof ViewPagerFixed.TabsView.TabView && ((ViewPagerFixed.TabsView.TabView) child).getId() == TAB_NEW) {
                anchor = child;
                break;
            }
        }
        ItemOptions.makeOptions(this, anchor)
                .add(R.drawable.msg_link, getString(R.string.ProxyListAddListRow), this::showAddListLinkDialog)
                .add(R.drawable.msg_addfolder, getString(R.string.ProxyListCreateRow), () -> ProxyRowMenu.askNewList(this, l -> selectList(l.id)))
                .show();
    }

    /** A list's tab, held: Update Now, Share, Rename, Remove; My Proxies and "+" have no menu. */
    private boolean onTabLongClick(int tabId, View view) {
        String listId = null;
        for (Map.Entry<String, Integer> e : tabIds.entrySet()) {
            if (e.getValue() == tabId) {
                listId = e.getKey();
                break;
            }
        }
        final ListsState.ListInfo l = listId == null ? null : ProxyListsStore.get().list(listId);
        if (l == null || getParentActivity() == null) {
            return false;
        }
        final String id = l.id;
        ItemOptions.makeOptions(this, view)
                .addIf("url".equals(l.sourceType), R.drawable.msg_retry, getString(R.string.ProxyListUpdateNow), () -> {
                    ProxyListsController.updateNow(id);
                    forEachListPage(ProxyListPage::refreshCard); // "Updating..." on its card (R136)
                })
                .add(R.drawable.msg_share, getString(R.string.ProxyListShareShort), () -> ProxyListPage.share(this, view, l))
                .add(R.drawable.msg_edit, getString(R.string.ProxyListEditList), () -> presentFragment(new ProxyListSettingsActivity(id))) // R140
                .add(R.drawable.msg_delete, getString(R.string.ProxyListRemoveButton), true, () -> ProxyListsController.confirmRemove(getParentActivity(), l, null))
                .show();
        return true;
    }

    private int glassTopInset() {
        if (simpleActionBar != null && simpleActionBar.getOccupyStatusBar()) {
            return Math.max(mSystemInsets.top, AndroidUtilities.statusBarHeight);
        }
        return mSystemInsets.top;
    }

    private void applyScrollInsets() {
        if (listView == null || scrollCoordinator == null) {
            return;
        }
        BaseFragmentSimpleGlass.setListViewParams(listView, glassTopInset(), mSystemInsets.bottom, ActionBar.getCurrentActionBarHeight(), 0);
        final ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) listView.getLayoutParams();
        scrollCoordinator.setVerticalBleed(-margins.topMargin, -margins.bottomMargin);
        scrollCoordinator.invalidateGeometry();
        if (listTopOverlay != null) {
            final int height = glassTopInset() + ActionBar.getCurrentActionBarHeight() + dp(44);
            final ViewGroup.LayoutParams params = listTopOverlay.getLayoutParams();
            if (params.height != height) {
                params.height = height;
                listTopOverlay.setLayoutParams(params);
            }
            updateTopOverlayTranslation();
        }
    }

    private void updateTopOverlayTranslation() {
        if (listTopOverlay == null) {
            return;
        }
        final float pinned = tabsPinnedAnimator == null ? 0f : tabsPinnedAnimator.getFloatValue();
        listTopOverlay.setTranslationY(-(1f - pinned) * dp(44));
    }

    @Override
    public void onInsets(int left, int top, int right, int bottom) {
        applyScrollInsets();
    }

    /** After rows above the tabs came or went: the tabs stay where they were pinned. */
    private void commonRowsChanged() {
        if (commonAdapter == null) {
            return;
        }
        final boolean pinned = scrollCoordinator != null && scrollCoordinator.areTabsPinned();
        commonAdapter.notifyDataSetChanged();
        if (pinned) {
            scrollCoordinator.alignCommonBoundaryToPin();
        }
    }

    private void updateRows(boolean notify) {
        // the rows above the tabs
        commonRowCount = 0;
        useProxyRow = commonRowCount++;
        if (useProxySettings && SharedConfig.currentProxy != null && SharedConfig.proxyList.size() > 1 && IS_PROXY_ROTATION_AVAILABLE) {
            rotationRow = commonRowCount++;
        } else {
            rotationRow = -1;
        }
        autoTestRow = ProxyAutoTestMenu.isNeeded() ? commonRowCount++ : -1;
        dnsRow = useProxySettings && SharedConfig.currentProxy != null && ProxyDnsMenu.isNeeded() ? commonRowCount++ : -1;
        useProxyShadowRow = commonRowCount++;
        boundaryRow = commonRowCount++;

        // My Proxies
        rowCount = 0;
        connectionsHeaderRow = hasLists ? -1 : rowCount++; // with tabs, its tab names it

        if (notify) {
            proxyList.clear();
            proxyList.addAll(hasLists ? myProxies() : SharedConfig.proxyList);

            boolean checking = false;
            if (!wasCheckedAllList) {
                for (SharedConfig.ProxyInfo info : proxyList) {
                    if (info.checking || info.availableCheckTime == 0) {
                        checking = true;
                        break;
                    }
                }
                if (!checking) {
                    wasCheckedAllList = true;
                }
            }

            boolean isChecking = checking;
            myOrderStale = false;
            final Map<SharedConfig.ProxyInfo, Integer> standing = new IdentityHashMap<>(); // those whose connection does not last come later
            for (SharedConfig.ProxyInfo info : proxyList) {
                standing.put(info, ProxyCheckScheduler.getInstance().standing(info));
            }
            Collections.sort(proxyList, (o1, o2) -> {
                long bias1 = SharedConfig.currentProxy == o1 ? -200000 : 0;
                if (!o1.available) {
                    bias1 += 100000;
                } else {
                    bias1 += 50000L * standing.get(o1);
                }
                long bias2 = SharedConfig.currentProxy == o2 ? -200000 : 0;
                if (!o2.available) {
                    bias2 += 100000;
                } else {
                    bias2 += 50000L * standing.get(o2);
                }
                return Long.compare(isChecking && o1 != SharedConfig.currentProxy ? SharedConfig.proxyList.indexOf(o1) * 10000L : o1.ping + bias1,
                        isChecking && o2 != SharedConfig.currentProxy ? SharedConfig.proxyList.indexOf(o2) * 10000L : o2.ping + bias2);
            });
            // Round 12: pinned proxies first (a stable move: the order above holds within each part).
            final ArrayList<SharedConfig.ProxyInfo> pinnedFirst = new ArrayList<>(proxyList.size());
            for (SharedConfig.ProxyInfo info : proxyList) {
                if (ProxyListsController.isPinned(info)) {
                    pinnedFirst.add(info);
                }
            }
            if (!pinnedFirst.isEmpty()) {
                for (SharedConfig.ProxyInfo info : proxyList) {
                    if (!ProxyListsController.isPinned(info)) {
                        pinnedFirst.add(info);
                    }
                }
                proxyList.clear();
                proxyList.addAll(pinnedFirst);
            }
        }

        if (!proxyList.isEmpty()) {
            proxyStartRow = rowCount;
            rowCount += proxyList.size();
            proxyEndRow = rowCount;
        } else {
            proxyStartRow = -1;
            proxyEndRow = -1;
        }
        proxyAddRow = rowCount++;
        proxyShadowRow = rowCount++;
        // Proxy Lists (round 16, H4): once no check of My Proxies runs, and some of them are unavailable.
        myUnavailableShown = myUnavailableNow();
        removeUnavailableRow = myUnavailableShown > 0 ? rowCount++ : -1;
        if (proxyList.size() >= 10) {
            deleteAllRow = rowCount++;
        } else {
            deleteAllRow = -1;
        }
        if (!hasLists) { // with lists, "+ New List" on the tabs has these
            addListShadowRow = deleteAllRow != -1 || removeUnavailableRow != -1 ? rowCount++ : -1;
            addListRow = rowCount++;
            createListRow = rowCount++;
            addListInfoRow = rowCount++;
        } else {
            addListShadowRow = -1;
            addListRow = -1;
            createListRow = -1;
            addListInfoRow = -1;
        }
        checkProxyList();
        if (notify) {
            commonRowsChanged();
            if (listAdapter != null) {
                listAdapter.notifyDataSetChanged();
            }
        }
    }

    /**
     * Round 16 (H4): how many of My Proxies "Remove unavailable" would take now (ProxyListsController.unavailableIn);
     * 0 while any of them is being checked, as the row waits for the answers.
     */
    private int myUnavailableNow() {
        if (proxyList.isEmpty()) {
            return 0;
        }
        final ProxyCheckScheduler scheduler = ProxyCheckScheduler.getInstance();
        for (SharedConfig.ProxyInfo info : proxyList) {
            if (info.checking || scheduler.isPending(info)) {
                return 0;
            }
        }
        return ProxyListsController.unavailableIn(ListMerger.MY_PROXIES).size();
    }

    /** Round 16: the row follows My Proxies' checks, at most four times a second. */
    private void scheduleMyUnavailable() {
        if (!myUnavailableUpdatePending) {
            myUnavailableUpdatePending = true;
            AndroidUtilities.runOnUIThread(myUnavailableUpdate, 250);
        }
    }

    private void refreshMyUnavailable() {
        if (listAdapter == null) {
            return;
        }
        final int now = myUnavailableNow();
        if ((now > 0) != (removeUnavailableRow != -1)) {
            final int oldCommon = commonRowCount;
            updateRows(false); // the row comes or goes; My Proxies keep their order
            if (commonRowCount != oldCommon) {
                commonRowsChanged();
            }
            listAdapter.notifyDataSetChanged();
        } else if (removeUnavailableRow != -1 && now != myUnavailableShown) {
            myUnavailableShown = now;
            listAdapter.notifyItemChanged(removeUnavailableRow); // only its count changed
        }
    }

    private void checkProxyList() {
        // Proxy Lists (SPEC §5.4): through the check scheduler. Rows on screen are asked for in onBindViewHolder; the
        // rest is swept on every change of the rows: a proxy once per 30 s window, but a new one (a list just added) at
        // once (REVIEW R181); 8 checks at once with the MTProto engine, 4 without, WEB proxies one at a time.
        listInFront(viewPager != null ? viewPager.getCurrentPosition() : initialPage());
    }

    /** The proxies of the tab in front of the user are checked before the other lists' (REVIEW R203), or they alone (R258: the user's choice). */
    private void listInFront(int page) {
        ProxyCheckScheduler.getInstance().onListShown(page > 0 && page <= pageLists.size() ? pageLists.get(page - 1) : ListMerger.MY_PROXIES);
        ProxyCheckScheduler.getInstance().requestSweep(SharedConfig.proxyList); // of all lists, those that are to be tested now
    }

    /** My Proxies (PLAN §3.1): proxies added by hand, or kept after their list dropped them. */
    private static List<SharedConfig.ProxyInfo> myProxies() {
        final ArrayList<SharedConfig.ProxyInfo> out = new ArrayList<>();
        final java.util.Set<String> my = ProxyListsStore.membersOf(ListMerger.MY_PROXIES);
        for (SharedConfig.ProxyInfo info : SharedConfig.proxyList) {
            if (my.contains(ProxyListsStore.identity(info.settings))) {
                out.add(info);
            }
        }
        return out;
    }

    /** The connected proxy first, then available ones by ping (those whose connection is known to last before the others, and the
     *  unstable ones after them), then those being checked, those nobody has asked yet, and the rest. */
    private static int listRank(SharedConfig.ProxyInfo info) {
        if (info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled()) {
            return 0;
        }
        if (info.available) {
            return 2 + ProxyCheckScheduler.getInstance().standing(info);
        }
        return info.checking ? 4 : ProxyCheckScheduler.getInstance().isUntested(info) ? 5 : 6;
    }

    static void sortForList(List<SharedConfig.ProxyInfo> proxies) {
        final Map<SharedConfig.ProxyInfo, Integer> ranks = new IdentityHashMap<>(); // first: what is known of a proxy has an age
        for (int i = 0; i < proxies.size(); i++) {
            ranks.put(proxies.get(i), listRank(proxies.get(i)));
        }
        Collections.sort(proxies, (a, b) -> { // stable: ties keep the list's order
            final int ra = ranks.get(a), rb = ranks.get(b);
            if (ra != rb) {
                return Integer.compare(ra, rb);
            }
            return ra >= 1 && ra <= 3 ? Long.compare(a.ping, b.ping) : 0;
        });
    }

    /** Connects to the proxy the user tapped: its row, or a list's Fastest. */
    private void connectTo(SharedConfig.ProxyInfo info) {
        useProxySettings = true;
        SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        info.settings.toSharedPreferences(editor);
        editor.putBoolean("proxy_enabled", useProxySettings);
        editor.commit();
        SharedConfig.currentProxy = info;
        updateProxyCells();
        final int oldRowCount = commonRowCount;
        updateRows(false);
        if (commonRowCount != oldRowCount) {
            commonRowsChanged(); // Auto-switch rows appeared above the tabs
        }
        RecyclerListView.Holder holder = listView == null ? null : (RecyclerListView.Holder) listView.findViewHolderForAdapterPosition(useProxyRow);
        if (holder != null && holder.itemView instanceof TextCheckCell) {
            TextCheckCell textCheckCell = (TextCheckCell) holder.itemView;
            textCheckCell.setChecked(true);
        }
        ConnectionsManager.setProxySettings(useProxySettings, SharedConfig.currentProxy.settings);
        // The user's choice ends a pending auto-switch, and gets a timeout of its own if the connection is down
        // (REVIEW R122). This screen updates itself, so it does not hear its own notification.
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.proxySettingsChanged);
    }

    private void updateProxyCells() {
        final RecyclerListView my = myList();
        if (my != null) {
            my.forAllChild(view -> {
                if (view instanceof TextDetailProxyCell) {
                    TextDetailProxyCell cell = (TextDetailProxyCell) view;
                    cell.setChecked(cell.currentInfo == SharedConfig.currentProxy);
                    cell.updateStatus();
                }
            });
        }
        forEachListPage(ProxyListPage::updateProxyCells);
    }

    /** Re-sorts My Proxies once none of them is being checked and its list is still (R21, R203). */
    private void scheduleResort() {
        final RecyclerListView my = myList();
        if (my != null && !ProxyCheckScheduler.getInstance().isChecking(proxyList) && my.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
            listResortPending = false;
            updateRows(true);
        } else {
            listResortPending = true;
        }
    }

    /**
     * "Add Proxy List" (PLAN §3.4): a list link, or the list's own https address. The clipboard is not read on its
     * own (Android 12+ shows a toast for that); the field takes a paste.
     */
    private void showAddListLinkDialog() {
        final Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        ThemeBind.textColor(editText, Theme.key_dialogTextBlack);
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint(getString(R.string.ProxyListLinkHint));
        editText.setSingleLine(true);
        editText.setBackground(null);
        editText.setLineColors(Theme.getColor(Theme.key_windowBackgroundWhiteInputField), Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated), Theme.getColor(Theme.key_text_RedRegular));
        editText.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        final FrameLayout container = new FrameLayout(context);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 0));
        new AlertDialog.Builder(context)
                .setTitle(getString(R.string.ProxyListAddListRow))
                .setView(container)
                .setPositiveButton(getString(R.string.Next), (dialog, which) -> {
                    final ProxyListLink link = toListLink(editText.getText().toString());
                    if (link == null) {
                        BulletinFactory.of(this).createErrorBulletin(getString(R.string.ProxyListInvalidLink)).show();
                        return;
                    }
                    ProxyListsController.showAddListAlert(getParentActivity(), link);
                })
                .setNegativeButton(getString(R.string.Cancel), null)
                .show();
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 200);
    }

    /** What was typed as a list's address: a list link, a proxy link that names its list, or an address (SPEC §3). */
    static ProxyListLink toListLink(String text) {
        return ProxyListLink.fromText(text);
    }

    @Override
    protected void onDialogDismiss(Dialog dialog) {
        DownloadController.getInstance(currentAccount).checkAutodownloadSettings();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (commonAdapter != null) {
            commonAdapter.notifyDataSetChanged();
        }
        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
        ProxyCheckScheduler.getInstance().onScreenResumed(this);
        forEachListPage(ProxyListPage::onResume);
        checkProxyList(); // their results may be old by now, or they were left out when another proxy screen closed (REVIEW R200)
    }

    @Override
    public void onPause() {
        super.onPause();
        ProxyCheckScheduler.getInstance().onScreenPaused(this);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxyChangedByRotation) {
            updateProxyCells();

            final int oldRowCount = commonRowCount;
            updateRows(false);
            if (commonRowCount != oldRowCount) {
                commonRowsChanged();
            }
        } else if (id == NotificationCenter.proxySettingsChanged) {
            updateRows(true);
            forEachListPage(ProxyListPage::updateProxyCells);
            refreshTabs(); // My Proxies' count
        } else if (id == NotificationCenter.proxyListsUpdated) {
            final int shownPosition = viewPager != null ? viewPager.getCurrentPosition() : 0;
            final String shownListId = shownPosition > 0 && shownPosition - 1 < pageLists.size() ? pageLists.get(shownPosition - 1) : null;
            final boolean changed = collectPages();
            if (!selectedItems.isEmpty()) {
                // Round 13: a deleted proxy leaves the selection; a removed list (or a new one) ends it.
                if (changed) {
                    clearSelection();
                } else if (selectedItems.retainAll(SharedConfig.proxyList)) {
                    if (selectedItems.isEmpty()) {
                        clearSelection();
                    } else {
                        selectionChanged();
                    }
                }
            }
            updateRows(true);
            if (changed) {
                syncPages(shownListId, shownPosition);
            } else {
                refreshTabs();
            }
            forEachListPage(ProxyListPage::rebuild);
        } else if (id == NotificationCenter.didUpdateConnectionState) {
            int state = ConnectionsManager.getInstance(account).getConnectionState();
            if (currentConnectionState != state) {
                currentConnectionState = state;
                if (viewPager != null && SharedConfig.currentProxy != null) {
                    final RecyclerListView my = myList();
                    int idx = proxyList.indexOf(SharedConfig.currentProxy);
                    if (my != null && idx >= 0) {
                        RecyclerListView.Holder holder = (RecyclerListView.Holder) my.findViewHolderForAdapterPosition(idx + proxyStartRow);
                        if (holder != null) {
                            TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;
                            cell.updateStatus();
                        }
                    }
                    forEachListPage(ProxyListPage::updateProxyCells);
                    scheduleMyUnavailable(); // round 16: the chosen proxy is never counted

                    if (currentConnectionState == ConnectionsManager.ConnectionStateConnected) {
                        updateRows(true);
                        forEachListPage(ProxyListPage::onConnected); // the proxy in use first there too (R137)
                    }
                }
            }
        } else if (id == NotificationCenter.proxyChecksStarted) {
            // Round 14: the rows of proxies that start being checked say so now, not when the answer comes.
            final RecyclerListView my = myList();
            if (my != null) {
                if (my.isAttachedToWindow()) { // the tab in front
                    final List<SharedConfig.ProxyInfo> onScreen = new ArrayList<>();
                    my.forAllChild(view -> {
                        if (view instanceof TextDetailProxyCell) {
                            onScreen.add(((TextDetailProxyCell) view).currentInfo);
                        }
                    });
                    ProxyCheckScheduler.getInstance().lookAgain(onScreen); // the proxy in use may have failed (REVIEW R200)
                }
                my.forAllChild(view -> {
                    if (view instanceof TextDetailProxyCell) {
                        ((TextDetailProxyCell) view).updateStatus();
                    }
                });
            }
            forEachListPage(ProxyListPage::onChecksStarted);
            scheduleMyUnavailable(); // round 16: the row goes while My Proxies are checked
        } else if (id == NotificationCenter.proxyCheckDone) {
            if (viewPager != null) {
                SharedConfig.ProxyInfo proxyInfo = (SharedConfig.ProxyInfo) args[0];
                final RecyclerListView my = myList();
                int idx = proxyList.indexOf(proxyInfo);
                if (my != null && idx >= 0) {
                    RecyclerListView.Holder holder = (RecyclerListView.Holder) my.findViewHolderForAdapterPosition(idx + proxyStartRow);
                    if (holder != null) {
                        TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;
                        cell.updateStatus();
                    }
                }
                forEachListPage(page -> page.onProxyChecked(proxyInfo));
                scheduleMyUnavailable(); // round 16: and comes back with their answers
                if (idx >= 0 && !ProxyCheckScheduler.getInstance().keepsOrder(proxyInfo)) {
                    myOrderStale = true; // round 13: a "Check Now" answer leaves the rows where they are
                }

                boolean checking = false;
                if (!wasCheckedAllList) {
                    for (SharedConfig.ProxyInfo info : proxyList) {
                        if (info.checking || info.availableCheckTime == 0) {
                            checking = true;
                            break;
                        }
                    }
                    if (!checking) {
                        wasCheckedAllList = true;
                    }
                }
                if (!checking && myOrderStale) {
                    scheduleResort(); // not on every result: rows would jump while checks run (R21)
                }
            }
        }
    }

    // ------------------------------------------------------------------ selection (round 13: every tab)

    private boolean isSelecting(String owner) {
        return !selectedItems.isEmpty() && TextUtils.equals(owner, selectionOwner);
    }

    /** Selects the proxy, or unselects it, in that tab; a selection in another tab ends first. */
    private void toggleSelection(String owner, SharedConfig.ProxyInfo info) {
        if (info == null || owner == null) {
            return;
        }
        if (!selectedItems.isEmpty() && !TextUtils.equals(owner, selectionOwner)) {
            clearSelection();
        }
        selectionOwner = owner;
        if (!selectedItems.remove(info)) {
            selectedItems.add(info);
        }
        selectionChanged();
    }

    private void clearSelection() {
        if (selectedItems.isEmpty() && selectionOwner == null) {
            return;
        }
        selectedItems.clear();
        selectionChanged();
        selectionOwner = null;
    }

    /** The action bar and the rows of the tab follow the selection. */
    private void selectionChanged() {
        final int count = selectedItems.size();
        final boolean shown = simpleActionBar.isActionModeShowed();
        if (count > 0) {
            if (saveMenuItem != null) {
                saveMenuItem.setVisibility(ListMerger.MY_PROXIES.equals(selectionOwner) ? View.GONE : View.VISIBLE);
            }
            simpleActionBar.setActionModeCount(count, shown);
            if (!shown) {
                simpleActionBar.showActionMode();
            }
        } else if (shown) {
            simpleActionBar.hideActionMode();
        }
        if (listAdapter != null) {
            listAdapter.selectionChanged();
        }
        forEachListPage(ProxyListPage::updateSelection);
    }

    /** The list a selection's proxies are named after (their names in it); null in My Proxies. */
    private static String namesFrom(String owner) {
        return ListMerger.MY_PROXIES.equals(owner) ? null : owner;
    }

    private void saveSelected(List<SharedConfig.ProxyInfo> chosen) {
        final int saved = ProxyListsController.saveToMyProxies(chosen);
        clearSelection();
        BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, saved > 0
                ? LocaleController.formatPluralString("ProxyListSavedToMyCount", saved)
                : getString(R.string.ProxyListAlreadyInMy)).show();
    }

    private void copySelected(List<SharedConfig.ProxyInfo> chosen, String owner) {
        if (AndroidUtilities.addToClipboard(ProxyListsController.linksText(chosen, namesFrom(owner)))) {
            if (chosen.size() == 1) {
                BulletinFactory.of(this).createCopyLinkBulletin().show();
            } else {
                BulletinFactory.of(this).createCopyBulletin(LocaleController.formatPluralString("ProxyListLinksCopied", chosen.size())).show();
            }
        }
        clearSelection();
    }

    private void shareSelected(List<SharedConfig.ProxyInfo> chosen, String owner) {
        final Context context = getParentActivity();
        clearSelection();
        if (context == null) {
            return;
        }
        // With their names, as a proxy's own Share does (R139, SPEC §2).
        final Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, ProxyListsController.linksText(chosen, namesFrom(owner)));
        final Intent chooserIntent = Intent.createChooser(shareIntent, getString(chosen.size() > 1 ? R.string.ShareLinks : R.string.ShareLink));
        chooserIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(chooserIntent);
    }

    /**
     * Delete of a selection, with one Undo for all (as a proxy's own Delete, round 12). The proxy in use stays: its
     * menu has no Delete either.
     */
    private void deleteSelected(List<SharedConfig.ProxyInfo> chosen) {
        boolean inUse = false;
        for (SharedConfig.ProxyInfo info : chosen) {
            if (info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled()) {
                inUse = true;
            }
        }
        final List<ProxyListsController.Deleted> deleted = ProxyListsController.deleteProxies(chosen);
        clearSelection();
        if (deleted.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin(getString(R.string.ProxyListInUseNotDeleted)).show();
            return;
        }
        boolean keptOut = false;
        for (ProxyListsController.Deleted d : deleted) {
            keptOut |= d.keptOutOfLists();
        }
        final String title = deleted.size() == 1 ? getString(R.string.ProxyListProxyDeleted)
                : LocaleController.formatPluralString("ProxyListProxiesDeleted", deleted.size());
        final String subtitle = inUse ? getString(R.string.ProxyListInUseKept)
                : keptOut ? getString(deleted.size() == 1 ? R.string.ProxyListProxyDeletedInfo : R.string.ProxyListProxiesDeletedInfo) : null;
        BulletinFactory.of(this).createUndoBulletin(title, subtitle, () -> ProxyListsController.undoDeletes(deleted), null).show();
    }

    /** The selection's "more" menu: Check Now, and Add to List. */
    private void showSelectionMore(List<SharedConfig.ProxyInfo> chosen, String owner) {
        if (getParentActivity() == null || moreMenuItem == null) {
            return;
        }
        ItemOptions.makeOptions(this, moreMenuItem)
                .add(R.drawable.msg_speed, getString(R.string.ProxyListCheckNow), () -> {
                    for (SharedConfig.ProxyInfo info : chosen) {
                        // As a proxy's own Check Now: at once, and the rows stay where they are when they answer.
                        ProxyCheckScheduler.getInstance().checkNow(info, null);
                    }
                    clearSelection(); // their rows say "Checking..." until they answer
                })
                .add(R.drawable.msg_addfolder, getString(R.string.ProxyListAddToList), () ->
                        ProxyRowMenu.chooseList(this, namesFrom(owner), list -> {
                            ProxyRowMenu.added(this, chosen, list);
                            clearSelection();
                        }))
                .show();
    }

    // ------------------------------------------------------------------ Auto-switch (round 12)

    /**
     * Telegram's notification row (title, a line of what is set, a switch): it lifts as a rounded card under its menu
     * ({@link ProxyRowMenu#rowOptions}).
     */
    private static final class AutoSwitchCell extends NotificationsCheckCell implements ItemOptions.ScrimView {
        AutoSwitchCell(Context context) {
            super(context);
            if (LocaleController.isRTL) {
                // The value line fades its last 16dp at the right edge (AnimatedTextView's gradient ellipsis), where a
                // right-to-left value ends: "Off" lost its last letter (emulator run 49228819993, 62-rtl-proxy-screen).
                for (int i = 0; i < getChildCount(); i++) {
                    if (getChildAt(i) instanceof org.telegram.ui.Components.AnimatedTextView) {
                        ((org.telegram.ui.Components.AnimatedTextView) getChildAt(i)).setEllipsizeByGradient(false);
                    }
                }
            }
        }
    }

    /** "5 seconds", "1 minute": a timeout of Auto-switch. */
    private static String timeoutText(int index) {
        final int seconds = ProxyRotationController.ROTATION_TIMEOUTS.get(Math.max(0, Math.min(index, ProxyRotationController.ROTATION_TIMEOUTS.size() - 1)));
        return seconds % 60 == 0 ? LocaleController.formatPluralString("Minutes", seconds / 60) : LocaleController.formatPluralString("Seconds", seconds);
    }

    /**
     * Round 12, the owner: "this part is crowded and long". Auto-switch is one row: its switch, and a line that says
     * what is set ("If down for 5 seconds · prefers the fastest"); the timeout and "Prefer the fastest" are in the menu
     * of the row. Before: a switch, a slider, two paragraphs and a second switch.
     */
    private void bindAutoSwitch(NotificationsCheckCell cell, boolean animated) {
        final boolean on = SharedConfig.proxyRotationEnabled;
        final String value;
        if (!on) {
            value = getString(R.string.ProxyListAutoSwitchOff);
        } else if (ProxyListsController.isSwitchToFastest()) {
            value = LocaleController.formatString(R.string.ProxyListAutoSwitchIfDownFastest, timeoutText(SharedConfig.proxyRotationTimeout));
        } else {
            value = LocaleController.formatString(R.string.ProxyListAutoSwitchIfDown, timeoutText(SharedConfig.proxyRotationTimeout));
        }
        if (animated) {
            cell.setChecked(on);
            cell.setValue(value);
        } else {
            cell.setTextAndValueAndCheck(getString(R.string.UseProxyRotation), value, on, autoTestRow != -1 || dnsRow != -1);
        }
    }

    private void refreshAutoSwitch() {
        if (listView == null || rotationRow < 0) {
            return;
        }
        final RecyclerView.ViewHolder holder = listView.findViewHolderForAdapterPosition(rotationRow);
        if (holder != null && holder.itemView instanceof NotificationsCheckCell) {
            bindAutoSwitch((NotificationsCheckCell) holder.itemView, true);
        }
    }

    /** The menu of the Auto-switch row: after how long without a connection, and "Prefer the fastest". */
    private void showAutoSwitchOptions(View row) {
        if (getParentActivity() == null) {
            return;
        }
        final ItemOptions options = ProxyRowMenu.rowOptions(this, row);
        options.addView(ProxyRowMenu.menuCaption(getParentActivity(), getString(R.string.ProxyListSwitchWhenDown)));
        for (int i = 0; i < ProxyRotationController.ROTATION_TIMEOUTS.size(); i++) {
            final int index = i;
            options.addChecked(SharedConfig.proxyRotationTimeout == i, timeoutText(i), () -> {
                SharedConfig.proxyRotationTimeout = index;
                if (!SharedConfig.proxyRotationEnabled) {
                    SharedConfig.proxyRotationEnabled = true; // choosing a timeout is choosing to switch
                }
                SharedConfig.saveConfig();
                ProxyRotationController.onSettingsChanged();
                refreshAutoSwitch();
            });
        }
        options.addGap();
        final boolean fastest = ProxyListsController.isSwitchToFastest();
        options.addChecked(fastest, getString(R.string.ProxyListPreferFastest), () -> {
            ProxyListsController.setSwitchToFastest(!fastest);
            if (!fastest && !SharedConfig.proxyRotationEnabled) {
                SharedConfig.proxyRotationEnabled = true; // it works under Auto-switch
                SharedConfig.saveConfig();
                ProxyRotationController.onSettingsChanged();
            }
            refreshAutoSwitch();
        });
        options.addView(ProxyRowMenu.menuCaption(getParentActivity(), getString(R.string.ProxyListPreferFastestInfo)));
        options.show();
    }

    /** The rows above the tabs: Use Proxy, Auto-switch and DNS (Telegram's own rows). */
    private class CommonAdapter extends RecyclerListView.SelectionAdapter {
        private final static int VIEW_TYPE_SHADOW = 0,
            VIEW_TYPE_TEXT_CHECK = 3,
            VIEW_TYPE_BOUNDARY = 8,
            VIEW_TYPE_AUTO_SWITCH = 9,
            VIEW_TYPE_MENU_ROW = 10;

        private final Context mContext;

        CommonAdapter(Context context) {
            mContext = context;
            setHasStableIds(true);
        }

        @Override
        public int getItemCount() {
            return commonRowCount;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            final int position = holder.getAdapterPosition();
            return position == useProxyRow || position == rotationRow || position == autoTestRow || position == dnsRow;
        }

        @Override
        public int getItemViewType(int position) {
            if (position == boundaryRow) {
                return VIEW_TYPE_BOUNDARY;
            } else if (position == useProxyRow) {
                return VIEW_TYPE_TEXT_CHECK;
            } else if (position == rotationRow) {
                return VIEW_TYPE_AUTO_SWITCH;
            } else if (position == autoTestRow || position == dnsRow) {
                return VIEW_TYPE_MENU_ROW;
            }
            return VIEW_TYPE_SHADOW;
        }

        @Override
        public long getItemId(int position) {
            if (position == useProxyRow) {
                return -4;
            } else if (position == rotationRow) {
                return -19; // a new id: the row is a different cell now (round 12)
            } else if (position == autoTestRow) {
                return -21;
            } else if (position == dnsRow) {
                return -20;
            } else if (position == useProxyShadowRow) {
                return -1;
            }
            return -12; // the boundary
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case VIEW_TYPE_BOUNDARY:
                    view = scrollCoordinator.createBoundarySpacer(mContext);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.MATCH_PARENT));
                    return new RecyclerListView.Holder(view);
                case VIEW_TYPE_TEXT_CHECK:
                    view = new TextCheckCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_AUTO_SWITCH:
                    view = new AutoSwitchCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_MENU_ROW:
                    view = new ProxyRowMenu.MenuRowCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_SHADOW:
                default:
                    view = new ShadowSectionCell(mContext);
                    break;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            switch (holder.getItemViewType()) {
                case VIEW_TYPE_TEXT_CHECK: {
                    TextCheckCell checkCell = (TextCheckCell) holder.itemView;
                    if (position == useProxyRow) {
                        checkCell.setTextAndCheck(getString(R.string.UseProxySettings), useProxySettings, rotationRow != -1 || autoTestRow != -1 || dnsRow != -1);
                    }
                    break;
                }
                case VIEW_TYPE_AUTO_SWITCH:
                    bindAutoSwitch((NotificationsCheckCell) holder.itemView, false);
                    break;
                case VIEW_TYPE_MENU_ROW:
                    if (position == autoTestRow) {
                        ((TextSettingsCell) holder.itemView).setTextAndValue(getString(R.string.ProxyListAutoTest), ProxyAutoTestMenu.value(), dnsRow != -1);
                    } else {
                        ((TextSettingsCell) holder.itemView).setTextAndValue(getString(R.string.ProxyListDns), ProxyDnsMenu.value(), false);
                    }
                    break;
            }
        }

        @SuppressWarnings("unchecked")
        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, @NonNull List payloads) {
            if (holder.getItemViewType() == VIEW_TYPE_TEXT_CHECK && payloads.contains(ListAdapter.PAYLOAD_CHECKED_CHANGED)) {
                TextCheckCell checkCell = (TextCheckCell) holder.itemView;
                if (position == useProxyRow) {
                    checkCell.setChecked(useProxySettings);
                }
            } else {
                super.onBindViewHolder(holder, position, payloads);
            }
        }

        @Override
        public void onViewAttachedToWindow(@NonNull RecyclerView.ViewHolder holder) {
            if (holder.getItemViewType() == VIEW_TYPE_TEXT_CHECK) {
                TextCheckCell checkCell = (TextCheckCell) holder.itemView;
                int position = holder.getAdapterPosition();
                if (position == useProxyRow) {
                    checkCell.setChecked(useProxySettings);
                }
            }
        }
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final static int VIEW_TYPE_SHADOW = 0,
            VIEW_TYPE_TEXT_SETTING = 1,
            VIEW_TYPE_HEADER = 2,
            VIEW_TYPE_INFO = 4,
            VIEW_TYPE_PROXY_DETAIL = 5;

        public static final int PAYLOAD_CHECKED_CHANGED = 0;
        public static final int PAYLOAD_SELECTION_CHANGED = 1;
        public static final int PAYLOAD_SELECTION_MODE_CHANGED = 2;

        private Context mContext;

        public ListAdapter(Context context) {
            mContext = context;

            setHasStableIds(true);
        }

        /** My Proxies' row at this position, selected or unselected (round 13: the same selection as the lists'). */
        public void toggleSelected(int position) {
            if (position < proxyStartRow || position >= proxyEndRow) {
                return;
            }
            toggleSelection(ListMerger.MY_PROXIES, proxyList.get(position - proxyStartRow));
        }

        public void clearSelected() {
            clearSelection();
        }

        /** The selection or its mode changed: My Proxies' rows follow. */
        void selectionChanged() {
            if (proxyStartRow >= 0 && proxyEndRow > proxyStartRow) {
                notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_MODE_CHANGED);
                notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_CHANGED);
            }
        }

        @Override
        public int getItemCount() {
            return rowCount;
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            switch (holder.getItemViewType()) {
                case VIEW_TYPE_SHADOW: {
                    break;
                }
                case VIEW_TYPE_TEXT_SETTING: {
                    TextSettingsCell textCell = (TextSettingsCell) holder.itemView;
                    ThemeBind.textColor(textCell.getTextView(), Theme.key_windowBackgroundWhiteBlackText);
                    if (position == proxyAddRow) {
                        textCell.setText(getString(R.string.AddProxy), deleteAllRow != -1);
                    } else if (position == deleteAllRow) {
                        ThemeBind.textColor(textCell.getTextView(), Theme.key_text_RedRegular);
                        textCell.setText(getString(R.string.DeleteAllProxies), false);
                    } else if (position == removeUnavailableRow) {
                        ThemeBind.textColor(textCell.getTextView(), Theme.key_text_RedRegular);
                        textCell.setText(LocaleController.formatPluralString("ProxyListRemoveUnavailableRow", myUnavailableShown), deleteAllRow != -1);
                    } else if (position == addListRow) {
                        ThemeBind.textColor(textCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
                        textCell.setText(getString(R.string.ProxyListAddListRow), true);
                    } else if (position == createListRow) {
                        ThemeBind.textColor(textCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
                        textCell.setText(getString(R.string.ProxyListCreateRow), false);
                    }
                    break;
                }
                case VIEW_TYPE_HEADER: {
                    HeaderCell headerCell = (HeaderCell) holder.itemView;
                    if (position == connectionsHeaderRow) {
                        headerCell.setText(getString(R.string.ProxyConnections));
                    }
                    break;
                }
                case VIEW_TYPE_INFO: {
                    TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                    if (position == addListInfoRow) {
                        cell.setText(getString(ProxyListsController.isAutoTestOff() ? R.string.ProxyListAddListInfoNoTest : R.string.ProxyListAddListInfo));
                    }
                    break;
                }
                case VIEW_TYPE_PROXY_DETAIL: {
                    TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;
                    SharedConfig.ProxyInfo info = proxyList.get(position - proxyStartRow);
                    ProxyCheckScheduler.getInstance().request(info, CheckQueue.Priority.VISIBLE, false); // a row on screen
                    cell.setProxy(info);
                    cell.updateStatus(); // a rebound row (another proxy, or a new name: "address · status") is not attached again
                    cell.setChecked(SharedConfig.currentProxy == info);
                    final boolean selecting = isSelecting(ListMerger.MY_PROXIES);
                    cell.setItemSelected(selecting && selectedItems.contains(proxyList.get(position - proxyStartRow)), false);
                    cell.setSelectionEnabled(selecting, false);
                    break;
                }
            }
        }

        @SuppressWarnings("unchecked")
        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, @NonNull List payloads) {
            if (holder.getItemViewType() == VIEW_TYPE_PROXY_DETAIL && !payloads.isEmpty()) {
                TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;
                if (payloads.contains(PAYLOAD_SELECTION_CHANGED)) {
                    cell.setItemSelected(isSelecting(ListMerger.MY_PROXIES) && selectedItems.contains(proxyList.get(position - proxyStartRow)), true);
                }
                if (payloads.contains(PAYLOAD_SELECTION_MODE_CHANGED)) {
                    cell.setSelectionEnabled(isSelecting(ListMerger.MY_PROXIES), true);
                }
            } else {
                super.onBindViewHolder(holder, position, payloads);
            }
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int position = holder.getAdapterPosition();
            return position == proxyAddRow || position == deleteAllRow || position == removeUnavailableRow || position == addListRow
                    || position == createListRow || position >= proxyStartRow && position < proxyEndRow;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case VIEW_TYPE_SHADOW:
                    view = new ShadowSectionCell(mContext);
                    break;
                case VIEW_TYPE_TEXT_SETTING:
                    view = new ProxyRowMenu.MenuRowCell(mContext); // Add Proxy's menu lifts it as a rounded card
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_HEADER:
                    view = new HeaderCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_INFO:
                    view = new TextInfoPrivacyCell(mContext);
                    break;
                case VIEW_TYPE_PROXY_DETAIL:
                default:
                    view = new TextDetailProxyCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public long getItemId(int position) {
            // Random stable ids, could be anything non-repeating
            if (position == proxyShadowRow) {
                return -2;
            } else if (position == proxyAddRow) {
                return -3;
            } else if (position == connectionsHeaderRow) {
                return -6;
            } else if (position == deleteAllRow) {
                return -8;
            } else if (position == removeUnavailableRow) {
                return -17;
            } else if (position == addListShadowRow) {
                return -13;
            } else if (position == addListRow) {
                return -14;
            } else if (position == createListRow) {
                return -15;
            } else if (position == addListInfoRow) {
                return -16;
            } else if (position >= proxyStartRow && position < proxyEndRow) {
                return proxyList.get(position - proxyStartRow).hashCode();
            } else {
                return -7;
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (position == proxyShadowRow || position == addListShadowRow) {
                return VIEW_TYPE_SHADOW;
            } else if (position == proxyAddRow || position == deleteAllRow || position == removeUnavailableRow || position == addListRow
                    || position == createListRow) {
                return VIEW_TYPE_TEXT_SETTING;
            } else if (position == connectionsHeaderRow) {
                return VIEW_TYPE_HEADER;
            } else if (position >= proxyStartRow && position < proxyEndRow) {
                return VIEW_TYPE_PROXY_DETAIL;
            } else {
                return VIEW_TYPE_INFO;
            }
        }
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> themeDescriptions = new ArrayList<>();


//        themeDescriptions.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_actionBarDefault));




        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR | ThemeDescription.FLAG_CHECKTAG | ThemeDescription.FLAG_IMAGECOLOR, new Class[]{TextDetailProxyCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteBlueText6));
        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR | ThemeDescription.FLAG_CHECKTAG | ThemeDescription.FLAG_IMAGECOLOR, new Class[]{TextDetailProxyCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText2));
        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR | ThemeDescription.FLAG_CHECKTAG | ThemeDescription.FLAG_IMAGECOLOR, new Class[]{TextDetailProxyCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGreenText));
        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR | ThemeDescription.FLAG_CHECKTAG | ThemeDescription.FLAG_IMAGECOLOR, new Class[]{TextDetailProxyCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_text_RedRegular));


        themeDescriptions.add(new ThemeDescription(listView, 0, new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrack));
        themeDescriptions.add(new ThemeDescription(listView, 0, new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrackChecked));


        return themeDescriptions;
    }

    /** theme editor: colors this page shows (former ThemeDescription keys) */
    @Override
    public void addThemeColorKeys(HashSet<Integer> keys) {
        super.addThemeColorKeys(keys);
        keys.add(Theme.key_windowBackgroundWhiteGrayText4);
        keys.add(Theme.key_windowBackgroundGrayShadow);
        keys.add(Theme.key_windowBackgroundWhiteGrayText2);
        keys.add(Theme.key_windowBackgroundWhiteBlackText);
        keys.add(Theme.key_windowBackgroundWhiteBlueHeader);
        keys.add(Theme.key_windowBackgroundWhiteGrayText3);
        keys.add(Theme.key_windowBackgroundWhiteValueText);
        keys.add(Theme.key_divider);
        keys.add(Theme.key_listSelector);
        keys.add(Theme.key_actionBarDefaultSelector);
        keys.add(Theme.key_actionBarDefaultTitle);
        keys.add(Theme.key_actionBarDefaultIcon);
        keys.add(Theme.key_actionBarDefault);
        keys.add(Theme.key_windowBackgroundWhite);
    }
}
