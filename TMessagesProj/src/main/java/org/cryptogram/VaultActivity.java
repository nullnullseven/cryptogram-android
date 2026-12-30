package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

public class VaultActivity extends UniversalFragment {

    private static final int SEAL = 1, MEMORY = 2, RESTART = 3, NOW = 4, WHEN = 10;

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
    protected CharSequence getTitle() {
        return t("vault.title");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asHeader(t("vault.disk")));
        items.add(UItem.asCheck(SEAL, t("vault.seal")).setChecked(Vault.wanted()));
        if (Vault.wanted()) {
            items.add(UItem.asCheck(MEMORY, t("vault.memory")).setChecked(Vault.memoryWanted()));
        }
        if (Vault.needsRestart()) {
            items.add(UItem.asButton(RESTART, t("vault.restart")).accent());
        }
        final int problem = Vault.problem();
        final String note = problem == Vault.NO_SPACE ? t("vault.space") : problem == Vault.FAILED ? t("vault.failed") : null;
        items.add(UItem.asShadow((note == null ? "" : "⚠️ " + note + "\n\n") + t(Vault.wanted() ? "vault.memoryNote" : "vault.sealNote")));
        items.add(UItem.asHeader(t("vault.cache")));
        final String[] names = {t("vault.never"), t("vault.spare"), t("vault.lock")};
        for (int i = 0; i < names.length; i++) {
            items.add(UItem.asRadio(WHEN + i, names[i]).setChecked(Cache.when() == i));
        }
        items.add(UItem.asButton(NOW, t("vault.now")));
        items.add(UItem.asShadow(t("vault.cacheNote")));
    }

    private void update() {
        listView.adapter.update(true);
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == SEAL) {
            if (Vault.wanted()) {
                Vault.want(false);
                update();
            } else {
                ask(t("vault.seal"), t("vault.sealText"), () -> Vault.want(true));
            }
        } else if (item.id == MEMORY) {
            if (Vault.memoryWanted()) {
                Vault.wantMemory(false);
                update();
            } else {
                ask(t("vault.memory"), t("vault.memoryText"), () -> Vault.wantMemory(true));
            }
        } else if (item.id == RESTART) {
            restart();
        } else if (item.id == NOW) {
            Cache.now(() -> {
                if (!isFinishing() && getParentActivity() != null) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.ic_delete, t("vault.done")).show();
                }
            });
        } else if (item.id >= WHEN) {
            Cache.setWhen(item.id - WHEN);
            update();
        }
    }

    private void ask(String title, String text, Runnable yes) {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(title)
                .setMessage(text)
                .setPositiveButton(t("lock.on"), (dialog, which) -> {
                    yes.run();
                    update();
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private static void restart() {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                final Context context = ApplicationLoader.applicationContext;
                final Intent usual = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
                context.startActivity(Intent.makeRestartActivityTask(usual.getComponent()));
                Process.killProcess(Process.myPid());
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }, 400);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
