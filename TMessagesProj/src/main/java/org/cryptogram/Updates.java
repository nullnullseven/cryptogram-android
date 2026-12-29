package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.SharedPreferences;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.Cells.DialogsHintCell;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Timer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Updates {

    private static final String LATEST = "https://github.com/nullnullseven/cryptogram-android/releases/latest";
    private static final Pattern RELEASE = Pattern.compile("https://github\\.com/nullnullseven/cryptogram-android/releases/tag/v(\\d{1,4}(?:\\.\\d{1,4}){1,3}-\\d{1,4})");
    private static final long DAY = 24 * 3600_000L, LATER = 3 * DAY, RETRY = 3600_000L;
    private static final int TIMEOUT = 10_000;
    private static long tried;

    private Updates() {}

    public static int telegramCode(int code) {
        return code - BuildConfig.CRYPTOGRAM_RELEASE + 1;
    }

    public static String version() {
        return BuildConfig.BUILD_VERSION_STRING + "-" + BuildConfig.CRYPTOGRAM_RELEASE;
    }

    public static boolean available() {
        return !BuildConfig.OWN_NAME && !Duress.isActive();
    }

    public static boolean isOn() {
        return Groups.prefs().getBoolean("updates", true);
    }

    public static void setOn(boolean value) {
        Groups.prefs().edit().putBoolean("updates", value).apply();
    }

    static boolean passed(long since, long time, long now) {
        return since <= 0 || since > now || now - since >= time;
    }

    static String releaseOf(String location) {
        final Matcher release = RELEASE.matcher(location == null ? "" : location);
        return release.matches() ? release.group(1) : null;
    }

    static boolean isNewer(String found, String own) {
        final String[] a = found.split("[.-]"), b = own.split("[.-]");
        final int last = Integer.parseInt(a[a.length - 1]) - Integer.parseInt(b[b.length - 1]);
        for (int i = 0; i < Math.max(a.length, b.length) - 1; i++) {
            final int one = i < a.length - 1 ? Integer.parseInt(a[i]) : 0, two = i < b.length - 1 ? Integer.parseInt(b[i]) : 0;
            if (one != two) {
                return one > two;
            }
        }
        return last > 0;
    }

    static void onList() {
        if (BuildConfig.OWN_NAME || Duress.covered() || !isOn() || !passed(Groups.prefs().getLong("updates_time", 0), DAY, System.currentTimeMillis())
                || tried != 0 && SystemClock.elapsedRealtime() - tried < RETRY) {
            return;
        }
        tried = SystemClock.elapsedRealtime();
        new Thread(() -> {
            try {
                final String release = releaseOf(ask());
                if (release != null) {
                    AndroidUtilities.runOnUIThread(() -> found(release));
                }
            } catch (Throwable e) {
                FileLog.e(e.toString());
            }
        }).start();
    }

    private static String ask() throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URL(LATEST).openConnection();
        final Timer timer = Rss.limit(connection, 2 * TIMEOUT);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT);
            connection.setReadTimeout(TIMEOUT);
            connection.setUseCaches(false);
            connection.setRequestMethod("HEAD");
            connection.setRequestProperty("User-Agent", "Mozilla/5.0");
            connection.getResponseCode();
            return connection.getHeaderField("Location");
        } finally {
            timer.cancel();
            connection.disconnect();
        }
    }

    private static void found(String release) {
        final SharedPreferences prefs = Groups.prefs();
        final boolean first = !release.equals(prefs.getString("updates_found", null));
        final SharedPreferences.Editor editor = prefs.edit().putLong("updates_time", System.currentTimeMillis()).putString("updates_found", release);
        if (first) {
            editor.remove("updates_later");
        }
        editor.apply();
        if (isNewer(release, version())) {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.isValidAccount(a)) {
                    NotificationCenter.getInstance(a).postNotificationName(NotificationCenter.premiumPromoUpdated);
                }
            }
        }
    }

    static String toShow(long now) {
        final SharedPreferences prefs = Groups.prefs();
        final String release = prefs.getString("updates_found", null);
        return release != null && isOn() && isNewer(release, version()) && passed(prefs.getLong("updates_later", 0), LATER, now) ? release : null;
    }

    public static boolean fill(DialogsHintCell cell, Runnable update) {
        final String release = available() ? toShow(System.currentTimeMillis()) : null;
        if (release == null) {
            return false;
        }
        cell.setText(t("updates.title", release), t("updates.text"));
        cell.setOnClickListener(v -> Browser.openInExternalBrowser(cell.getContext(), LATEST, false));
        cell.setOnCloseListener(v -> {
            Groups.prefs().edit().putLong("updates_later", System.currentTimeMillis()).apply();
            update.run();
        });
        return true;
    }
}
