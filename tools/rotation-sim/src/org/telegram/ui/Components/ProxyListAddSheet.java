package org.telegram.ui.Components;
import java.util.ArrayList;
/** Sim stub: no screen, so the dialog path is taken; a sheet opened from a post is recorded. */
public class ProxyListAddSheet {
    public static final ArrayList<Object[]> opened = new ArrayList<>();
    public static boolean show(org.telegram.utils.proxy.lists.ProxyListLink link) { return false; }
    public static boolean show(org.telegram.ui.ActionBar.BaseFragment fragment, org.telegram.utils.proxy.lists.ProxyListLink link,
                               org.telegram.utils.proxy.lists.ProxyListCard.Poster poster) {
        opened.add(new Object[] {link, poster});
        return true;
    }
}
