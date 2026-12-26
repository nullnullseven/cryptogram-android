package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.SharedPreferences;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.MainTabsActivity;

/** Two reminders: once to turn the backup on, and every month to keep a copy outside the phone. Main thread only. */
final class BackupHints {

    private BackupHints() {}

    static final int NOTHING = 0, TURN_ON = 1, START_MONTH = 2, SAVE_OUTSIDE = 3;
    static final long MONTH = 30 * 24 * 3600_000L;

    private static final Runnable inList = () -> show(false), inChat = () -> show(true);

    /** The list of chats is on the screen. */
    static void onList() {
        later(inList);
    }

    /** The lock has just been turned on: the chat opens again now, the question comes after that. */
    static void onLocked() {
        later(inChat);
    }

    private static void later(Runnable hint) {
        AndroidUtilities.cancelRunOnUIThread(hint);
        AndroidUtilities.runOnUIThread(hint, 1500);
    }

    /** last: when a copy was saved outside or the reminder was shown, whichever is later; 0 if never. */
    static int due(boolean backupOn, boolean asked, boolean monthly, long last, long now) {
        if (!backupOn) {
            return asked ? NOTHING : TURN_ON;
        }
        if (!monthly) {
            return NOTHING;
        }
        if (last <= 0 || last > now) {
            return START_MONTH; // never yet, or the clock of the phone was wrong
        }
        return now - last >= MONTH ? SAVE_OUTSIDE : NOTHING;
    }

    static boolean monthly(int account) {
        return !Groups.prefs().getBoolean("hint_off_" + user(account), false);
    }

    static void setMonthly(int account, boolean value) {
        Groups.prefs().edit().putBoolean("hint_off_" + user(account), !value).apply();
    }

    static void startMonth(int account) {
        Groups.prefs().edit().putLong("hint_time_" + user(account), System.currentTimeMillis()).apply();
    }

    private static long user(int account) {
        return UserConfig.getInstance(account).getClientUserId();
    }

    /** Where a question may be asked now: the list of chats or a chat with nothing over it; null if nowhere. */
    static BaseFragment screen(boolean chat) {
        if (Duress.covered() || ApplicationLoader.mainInterfacePaused) {
            return null; // the list of chats will ask next time
        }
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment instanceof MainTabsActivity) {
            fragment = ((MainTabsActivity) fragment).getCurrentVisibleFragment();
        }
        if (fragment == null || fragment.getParentActivity() == null || fragment.getVisibleDialog() != null
                || !(chat ? fragment instanceof ChatActivity : fragment instanceof DialogsActivity && ((DialogsActivity) fragment).isMainDialogList())) {
            return null;
        }
        return fragment;
    }

    private static void show(boolean chat) {
        final BaseFragment screen = screen(chat);
        if (screen == null) {
            return;
        }
        final int account = screen.getCurrentAccount();
        if (Groups.lockedChats(account).isEmpty() || Groups.crypto(account) == null) {
            return;
        }
        final SharedPreferences prefs = Groups.prefs();
        final String asked = "hint_asked_" + user(account);
        switch (due(Backups.secret(account) != null, prefs.getBoolean(asked, false), monthly(account), prefs.getLong("hint_time_" + user(account), 0), System.currentTimeMillis())) {
            case TURN_ON:
                if (screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                        .setTitle(t("hint.onTitle"))
                        .setMessage(t("hint.onText"))
                        .setPositiveButton(t("lock.on"), (d, w) -> screen.presentFragment(new BackupActivity(BackupActivity.ENABLE)))
                        .setNegativeButton(t("hint.later"), null)
                        .create()) != null) {
                    prefs.edit().putBoolean(asked, true).apply();
                }
                break;
            case START_MONTH:
                startMonth(account);
                break;
            case SAVE_OUTSIDE:
                if (screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                        .setTitle(t("hint.outTitle"))
                        .setMessage(t("hint.outText"))
                        .setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> screen.presentFragment(new BackupActivity(BackupActivity.TO_FILE)))
                        .setNegativeButton(t("hint.later"), null)
                        .setNeutralButton(t("hint.never"), (d, w) -> setMonthly(account, false))
                        .create()) != null) {
                    startMonth(account);
                }
                break;
        }
    }
}
