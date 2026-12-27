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

import java.util.Arrays;

/** There is internet, but no Telegram: a button to the proxy settings, and what to try if proxies do not help. Main thread only. */
public final class ConnectionHelp {

    private ConnectionHelp() {}

    private static final long PATIENCE = 10_000, RECHECK = 5_000, PAUSE = 120_000;

    private static final int SKIP = Tunnel.isAvailable() ? 0 : 1;
    public static final String[] NAMES = Arrays.copyOfRange(new String[]{"WireGuard / AmneziaWG", "Amnezia VPN", "Red Shield VPN", "Mullvad VPN", "ByeByeDPI"}, SKIP, 5);
    private static final String[] NOTES = {"", "Google Play", "Google Play", "Google Play", "GitHub"};
    private static final String[] TARGETS = {"", "org.amnezia.vpn", "com.redshieldvpn.app", "net.mullvad.mullvadvpn", "https://github.com/romanvht/ByeByeDPI"};

    private static final Runnable check = ConnectionHelp::check;
    private static boolean scheduled;
    private static long nextTime;
    private static Bulletin shown;

    public static String note(int index) {
        return index + SKIP == 0 ? Tunnel.isOn() ? "✓" : "" : NOTES[index + SKIP];
    }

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
        Tunnel.nudge();
        final BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (Duress.isActive() || SharedConfig.appLocked || !ApplicationLoader.isNetworkOnline() || SystemClock.elapsedRealtime() < nextTime
                || shown != null && shown.isShowing() || !BulletinFactory.canShowBulletin(fragment) || fragment.getVisibleDialog() != null
                || fragment instanceof ProxyListActivity || fragment instanceof ProxySettingsActivity || fragment instanceof TunnelActivity) {
            return;
        }
        nextTime = SystemClock.elapsedRealtime() + PAUSE;
        final boolean tunnel = Tunnel.isOn();
        shown = BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error,
                tunnel ? t("wg.dead") : trouble == 2 ? t("net.proxyDead") : t("net.none"),
                tunnel ? t("wg.deadText") : trouble == 2 ? t("net.another") : t("net.blocked"),
                tunnel ? t("wg.open") : t("net.proxy"), () -> {
                    final BaseFragment last = LaunchActivity.getSafeLastFragment();
                    if (last != null) {
                        last.presentFragment(tunnel ? new TunnelActivity() : new ProxyListActivity());
                    }
                });
        shown.setDuration(-1); // stays until the connection is back or it is swiped away
        shown.show();
    }

    public static void open(Context context, int index) {
        if (index + SKIP == 0) {
            final BaseFragment last = LaunchActivity.getSafeLastFragment();
            if (last != null) {
                last.presentFragment(new TunnelActivity());
            }
            return;
        }
        final String target = TARGETS[index + SKIP];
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
