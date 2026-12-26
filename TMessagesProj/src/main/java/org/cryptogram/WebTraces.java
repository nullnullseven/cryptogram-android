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

/** Each time the app locks, the browser inside it forgets what was opened: history, searches, cookies, what sites have stored, cache. */
public final class WebTraces {

    private static boolean planned;

    private WebTraces() {}

    /** A web page is about to be shown, see {@link Device#mask}. Without this every lock would start the whole browser only to clean it. */
    public static void used() {
        if (!Extras.webUsed()) {
            Extras.setWebUsed(true);
        }
    }

    /** The quick view of a web page is made on the phone, without asking Telegram, which would see the address. */
    public static final boolean OWN_VIEW = true;

    /** Main thread. The lock screen is shown first. */
    public static void onLock() {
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
        Extras.setWebUsed(open); // a page that is still open will leave new traces: again next time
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
            final WebView view = new WebView(context); // the cache is one for the whole app
            view.clearCache(true);
            view.destroy();
        });
    }

    /** One failure must not stop the rest; the phone may have no WebView at all. */
    private static void step(Runnable step) {
        try {
            step.run();
        } catch (Throwable e) {
            FileLog.e(e);
            Extras.setWebUsed(true);
        }
    }
}
