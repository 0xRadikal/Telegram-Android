package org.telegram.ui.ActionBar;
import java.util.ArrayList;
/** Stub: a screen that can open another (each one opened is recorded). */
public class BaseFragment {
    public static final ArrayList<BaseFragment> presented = new ArrayList<>();
    public android.app.Activity getParentActivity() { return new android.app.Activity(); }
    public boolean presentFragment(BaseFragment fragment) { presented.add(fragment); return true; }
}
