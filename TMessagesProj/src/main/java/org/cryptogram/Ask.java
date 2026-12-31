package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;
import org.telegram.utils.recorder.round.RoundVideoSession;
import org.telegram.utils.settings.SharedSettings;

public final class Ask {

    private Ask() {}

    private static boolean agreed, chosen, placed;
    private static Dialog shown;

    public static boolean join(Context context, boolean channel, Runnable run) {
        return hold(context, channel ? t("ask.join") : t("ask.enter"), channel ? t("ask.joinText") : t("ask.enterText"), run, null);
    }

    public static boolean like(Context context, boolean channel, Runnable run, Utilities.Callback<Dialog> show) {
        return hold(context, t("ask.like"), channel ? t("ask.likeText") : t("ask.likeChatText"), run, show);
    }

    public static boolean call(Context context, TLRPC.User user, boolean video, Runnable run) {
        return hold(Extras.askCalls(), context, LocaleController.getString(video ? R.string.VideoCallAlertTitle : R.string.CallAlertTitle),
                AndroidUtilities.replaceTags(LocaleController.formatString(video ? R.string.VideoCallAlert : R.string.CallAlert, UserObject.getUserName(user))), run, null);
    }

    static boolean isApp(String name, String type) {
        return "application/vnd.android.package-archive".equalsIgnoreCase(type)
                || name != null && name.trim().toLowerCase(java.util.Locale.ROOT).matches("(?s).*\\.(apk|apks|apkm|xapk)");
    }

    public static boolean app(Activity activity, String name, String type, Runnable open) {
        if (agreed || Duress.isActive() || !isApp(name, type)) {
            return false;
        }
        if (activity == null || activity.isFinishing() || SharedConfig.appLocked || shown != null && shown.isShowing()) {
            return true;
        }
        final AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(t("apk.title")).setMessage(t("apk.text"))
                .setPositiveButton(t("apk.open"), (d, which) -> agreed(open))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        shown = dialog;
        dialog.show();
        dialog.redPositive();
        return true;
    }

    static boolean placeAllowed() {
        return placed;
    }

    static boolean place(boolean live, Runnable send) {
        final Activity activity = LaunchActivity.instance;
        if (Duress.isActive() || SharedConfig.appLocked || activity == null || activity.isFinishing() || shown != null && shown.isShowing()) {
            return false;
        }
        final AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(t("place.title")).setMessage(live ? t("place.live") : t("place.text"))
                .setPositiveButton(t("place.send"), (d, which) -> {
                    placed = true;
                    try {
                        send.run();
                    } finally {
                        placed = false;
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        shown = dialog;
        dialog.show();
        dialog.redPositive();
        return true;
    }

    public static void agreed(Runnable run) {
        agreed = true;
        try {
            run.run();
        } finally {
            agreed = false;
        }
    }

    public static boolean camera(Context context, Runnable run) {
        final int choice = Extras.roundCamera();
        if (choice == Extras.CAMERA_LAST || chosen) {
            return false;
        }
        if (choice != Extras.CAMERA_ASK) {
            face(choice == Extras.CAMERA_FRONT);
            return false;
        }
        final Activity activity = AndroidUtilities.findActivity(context);
        if (activity == null || activity.isFinishing()) {
            return false;
        }
        if (shown != null && shown.isShowing()) {
            return true;
        }
        shown = new AlertDialog.Builder(activity).setTitle(t("cam.which"))
                .setItems(new CharSequence[]{t("cam.front"), t("cam.rear")}, (dialog, which) -> {
                    face(which == 0);
                    chosen = true;
                    try {
                        run.run();
                    } finally {
                        chosen = false;
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        shown.show();
        return true;
    }

    private static void face(boolean front) {
        SharedSettings.roundVideoLastCamera.set(front ? RoundVideoSession.CameraFacing.FRONT : RoundVideoSession.CameraFacing.BACK);
    }

    private static boolean hold(Context context, String title, String text, Runnable run, Utilities.Callback<Dialog> show) {
        return hold(Extras.askFirst(), context, title, text, run, show);
    }

    private static boolean hold(boolean asks, Context context, CharSequence title, CharSequence text, Runnable run, Utilities.Callback<Dialog> show) {
        if (agreed || !asks) {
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
                    agreed(run);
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
