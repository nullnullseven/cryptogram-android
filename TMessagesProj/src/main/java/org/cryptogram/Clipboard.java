package org.cryptogram;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

public final class Clipboard {

    private static final long TIME = 60_000;
    private static String copied;
    private static final Runnable wipe = Clipboard::wipe;

    private Clipboard() {}

    public static void onCopy(ClipData clip) {
        AndroidUtilities.cancelRunOnUIThread(wipe);
        copied = null;
        if (Duress.isActive() || !Groups.encryptedChatOpen()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 24) {
            final PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        copied = text(clip);
        AndroidUtilities.runOnUIThread(wipe, TIME);
    }

    private static String text(ClipData clip) {
        return clip == null || clip.getItemCount() == 0 ? null : String.valueOf(clip.getItemAt(0).getText());
    }

    private static void wipe() {
        final String ours = copied;
        copied = null;
        if (ours == null) {
            return;
        }
        try {
            final ClipboardManager clipboard = (ClipboardManager) ApplicationLoader.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE);
            final ClipData now = clipboard.getPrimaryClip();
            if (now != null && !ours.equals(text(now))) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 28) {
                clipboard.clearPrimaryClip();
            } else {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
