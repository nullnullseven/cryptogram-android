package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.ProxyListActivity;
import org.telegram.ui.ProxySettingsActivity;

/** There is internet, but no Telegram: a button to the proxy settings, and what to try if proxies do not help. Main thread only. */
public final class ConnectionHelp {

    private ConnectionHelp() {}

    private static final long PATIENCE = 10_000, RECHECK = 5_000, PAUSE = 120_000;

    public static final String[] NAMES = {"Amnezia VPN", "Red Shield VPN", "Mullvad VPN", "Orbot", "Tor VPN", "ByeByeDPI"};
    public static final String[] NOTES = {"Google Play", "Google Play", "Google Play", "Google Play", "Google Play, beta", "GitHub"};
    private static final String[] TARGETS = {"org.amnezia.vpn", "com.redshieldvpn.app", "net.mullvad.mullvadvpn", "org.torproject.android", "org.torproject.vpn", "https://github.com/romanvht/ByeByeDPI"};

    private static final Runnable check = ConnectionHelp::check;
    private static boolean scheduled;
    private static long nextTime;
    private static Bulletin shown;

    /** 0 - all right or no internet at all, 1 - Telegram does not answer, 2 - the proxy does not answer. */
    private static int trouble() {
        final int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        return state == ConnectionsManager.ConnectionStateConnecting ? 1 : state == ConnectionsManager.ConnectionStateConnectingToProxy ? 2 : 0;
    }

    /** Called whenever the state of the connection changes and when the app comes to the screen. */
    public static void onState() {
        if (trouble() != 0) {
            if (!scheduled) {
                schedule(PATIENCE);
            }
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(check);
        scheduled = false;
        nextTime = 0;
        if (shown != null) {
            shown.hide();
            shown = null;
        }
    }

    private static void schedule(long delay) {
        scheduled = true;
        AndroidUtilities.cancelRunOnUIThread(check);
        AndroidUtilities.runOnUIThread(check, delay);
    }

    private static void check() {
        scheduled = false;
        final int trouble = trouble();
        if (trouble == 0 || ApplicationLoader.mainInterfacePaused) {
            return; // onState() comes again
        }
        schedule(RECHECK);
        final BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (Duress.isActive() || SharedConfig.appLocked || !ApplicationLoader.isNetworkOnline() || SystemClock.elapsedRealtime() < nextTime
                || shown != null && shown.isShowing() || !BulletinFactory.canShowBulletin(fragment) || fragment.getVisibleDialog() != null
                || fragment instanceof ProxyListActivity || fragment instanceof ProxySettingsActivity) {
            return;
        }
        nextTime = SystemClock.elapsedRealtime() + PAUSE;
        shown = BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error,
                trouble == 2 ? t("net.proxyDead") : t("net.none"),
                trouble == 2 ? t("net.another") : t("net.blocked"),
                t("net.proxy"), () -> {
                    final BaseFragment last = LaunchActivity.getSafeLastFragment();
                    if (last != null) {
                        last.presentFragment(new ProxyListActivity());
                    }
                });
        shown.setDuration(-1); // stays until the connection is back or it is swiped away
        shown.show();
    }

    /** What a proxy does not cover, and what to do about it. */
    public static String text() {
        return t("net.leaks") + "\n\n" + t("net.helpText");
    }

    public static void open(Context context, int index) {
        final String target = TARGETS[index];
        if (target.startsWith("https://")) {
            Links.allow(target);
            Browser.openUrl(context, target);
            return;
        }
        try {
            context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            final String page = "https://play.google.com/store/apps/details?id=" + target;
            Links.allow(page);
            Browser.openUrl(context, page);
        }
    }
}
