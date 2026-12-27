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

public final class Ask {

    private Ask() {}

    private static boolean agreed;
    private static Dialog shown;

    public static boolean join(Context context, boolean channel, Runnable run) {
        return hold(context, channel ? t("ask.join") : t("ask.enter"), channel ? t("ask.joinText") : t("ask.enterText"), run, null);
    }

    public static boolean like(Context context, boolean channel, Runnable run, Utilities.Callback<Dialog> show) {
        return hold(context, t("ask.like"), channel ? t("ask.likeText") : t("ask.likeChatText"), run, show);
    }

    private static boolean hold(Context context, String title, String text, Runnable run, Utilities.Callback<Dialog> show) {
        if (agreed || !Extras.askFirst()) {
            return false;
        }
        if (SharedConfig.appLocked) {
            return true;
        }
        Activity activity = AndroidUtilities.findActivity(context);
        if (activity == null || activity.isFinishing()) {
            activity = LaunchActivity.instance;
        }
        if (activity == null || activity.isFinishing()) {
            return false;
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
