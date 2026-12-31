package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.Manifest;
import android.app.Activity;

import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

public final class Friends {

    private Friends() {}

    public static boolean offered(int account) {
        return !Duress.isActive() && !UserConfig.getInstance(account).syncContacts;
    }

    public static boolean ask(BaseFragment fragment, Runnable agreed) {
        final Activity activity = fragment.getParentActivity();
        if (activity == null || Duress.isActive()) {
            return false;
        }
        fragment.showDialog(new AlertDialog.Builder(activity).setTitle(t("friends.title")).setMessage(t("friends.text"))
                .setPositiveButton(t("friends.on"), (dialog, which) -> agreed.run())
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
        return true;
    }

    public static void permit(Activity activity) {
        if (activity == null || ContactsController.hasContactsPermission()) {
            return;
        }
        try {
            activity.requestPermissions(new String[]{Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS, Manifest.permission.GET_ACCOUNTS}, 1);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
