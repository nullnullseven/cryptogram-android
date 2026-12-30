package org.cryptogram;

import android.content.Context;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.webkit.WebView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.bots.BotWebViewSheet;
import org.telegram.ui.web.AddressBarList;
import org.telegram.ui.web.BrowserHistory;
import org.telegram.ui.web.WebMetadataCache;

import java.util.ArrayList;

public final class WebTraces {

    private static boolean planned;

    private WebTraces() {}

    public static void used() {
        if (!Extras.webUsed()) {
            Extras.setWebUsed(true);
        }
    }

    public static final boolean OWN_VIEW = true;

    public static void onLock() {
        Cache.onLock();
        if (planned || !Extras.wipeWeb() || !Extras.webUsed()) {
            return;
        }
        planned = true;
        AndroidUtilities.runOnUIThread(() -> {
            planned = false;
            wipe();
        });
    }

    private static void wipe() {
        boolean open = !ArticleViewer.activeSheets.isEmpty() || !BotWebViewSheet.activeSheets.isEmpty();
        for (ArrayList<?> tabs : BottomSheetTabs.tabs.values()) {
            open |= !tabs.isEmpty();
        }
        Extras.setWebUsed(open);
        final Context context = ApplicationLoader.applicationContext;
        step(BrowserHistory::cryptogramWipe);
        step(() -> AddressBarList.clearRecentSearches(context));
        step(() -> WebMetadataCache.getInstance().clear());
        step(() -> WebStorage.getInstance().deleteAllData());
        step(() -> {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
        });
        step(() -> {
            final WebView view = new WebView(context);
            view.clearCache(true);
            view.destroy();
        });
    }

    private static void step(Runnable step) {
        try {
            step.run();
        } catch (Throwable e) {
            FileLog.e(e);
            Extras.setWebUsed(true);
        }
    }
}
