package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

/** One question before joining and before a reaction: both are seen by others, and a finger slips easily. Main thread only. */
public final class Ask {

    private Ask() {}

    private static boolean agreed;
    private static Dialog shown;

    /** True if it has to wait: run is called after the user agrees, and inside it nothing is asked again. */
    public static boolean join(Context context, boolean channel, Runnable run) {
        return hold(context, channel ? t("ask.join") : t("ask.enter"), channel ? t("ask.joinText") : t("ask.enterText"), run, null);
    }

    /** @param show for a screen that has to know about its dialogs, may be null */
    public static boolean like(Context context, boolean channel, Runnable run, Utilities.Callback<Dialog> show) {
        return hold(context, t("ask.like"), channel ? t("ask.likeText") : t("ask.likeChatText"), run, show);
    }

    private static boolean hold(Context context, String title, String text, Runnable run, Utilities.Callback<Dialog> show) {
        if (agreed || !Extras.askFirst()) {
            return false;
        }
        if (SharedConfig.appLocked) {
            return true; // no question over the lock screen, and nothing is sent from behind it
        }
        Activity activity = AndroidUtilities.findActivity(context);
        if (activity == null || activity.isFinishing()) {
            activity = LaunchActivity.instance;
        }
        if (activity == null || activity.isFinishing()) {
            return false; // no screen to ask on
        }
        if (shown != null && shown.isShowing()) {
            return true;
        }
        shown = new AlertDialog.Builder(activity).setTitle(title).setMessage(text)
                .setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) -> {
                    agreed = true;
                    try {
                        run.run();
                    } finally {
                        agreed = false;
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        if (show != null) {
            show.run(shown);
        } else {
            shown.show();
        }
        return true;
    }
}
