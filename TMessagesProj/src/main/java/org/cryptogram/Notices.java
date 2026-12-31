package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;

import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

public class Notices extends UniversalFragment {

    private static final int SHOW = 1, BATTERY = 2, LINE = 3, SIGNED = 4, SIGNAL = 5, SHOWN = 6, BREAKS = 7, MUTED = 8;

    private final Runnable tick = this::refresh;

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        final View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    public void onPause() {
        super.onPause();
        AndroidUtilities.cancelRunOnUIThread(tick);
    }

    private void refresh() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
        AndroidUtilities.runOnUIThread(tick, 5000);
    }

    @Override
    protected CharSequence getTitle() {
        return t("keep.check");
    }

    private static UItem item(int id, String name, boolean good) {
        return UItem.asButton(id, (good ? "✅ " : "⚠️ ") + name, good ? t("safety.yes") : t("safety.no"));
    }

    static String when(long time) {
        return time == 0 ? t("keep.never") : LocaleController.formatDateAudio(time / 1000, true);
    }

    static long clock(long since, long sinceNow, long now) {
        return since == 0 ? 0 : now - (sinceNow - since);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final Context context = ApplicationLoader.applicationContext;
        final long[] state = ConnectionsManager.native_getPushState(currentAccount);
        items.add(item(SHOW, t("keep.allowed"), NotificationManagerCompat.from(context).areNotificationsEnabled()));
        items.add(item(BATTERY, t("keep.battery"), ((PowerManager) context.getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(context.getPackageName())));
        if (state[5] == 0) {
            items.add(item(LINE, t("keep.line"), state[0] != 0));
            items.add(item(SIGNED, t("keep.signed"), state[2] != 0));
            items.add(UItem.asButton(SIGNAL, t("keep.signal"), when(clock(state[3], SystemClock.elapsedRealtime(), System.currentTimeMillis()))));
        }
        items.add(UItem.asButton(SHOWN, t("keep.shown"), when(KeepAlive.lastShown)));
        final long[] muted = KeepAlive.muted(currentAccount);
        if (muted != null) {
            items.add(UItem.asButton(MUTED, "🔕 " + t("keep.muted"), when(muted[2])));
        }
        if (state[5] == 0) {
            items.add(UItem.asButton(BREAKS, t("keep.breaks"), String.valueOf(state[4])));
        }
        items.add(UItem.asShadow(t("keep.checkNote")));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        final long[] muted = KeepAlive.muted(currentAccount);
        if (item.id == MUTED && muted != null) {
            showDialog(new AlertDialog.Builder(getParentActivity()).setTitle(t("keep.muted")).setMessage(DialogObject.getName(currentAccount, muted[1]))
                    .setPositiveButton(LocaleController.getString(R.string.NotificationsTurnOn), (dialog, which) -> {
                        NotificationsController.getInstance(currentAccount).setDialogNotificationsSettings(muted[1], 0, NotificationsController.SETTING_MUTE_UNMUTE);
                        KeepAlive.forgetMuted();
                        refresh();
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
            return;
        }
        final String name = ApplicationLoader.applicationContext.getPackageName();
        try {
            if (item.id == SHOW) {
                getParentActivity().startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + name)));
            } else if (item.id == BATTERY) {
                getParentActivity().startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
