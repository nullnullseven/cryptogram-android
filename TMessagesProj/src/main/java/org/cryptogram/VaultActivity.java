package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

public class VaultActivity extends UniversalFragment {

    private static final int SEAL = 1, MEMORY = 2, RESTART = 3, NOW = 4, PASSWORD = 5, CHANGE = 6, IDLE = 7, CHIP = 8, WHEN = 10;
    private static final int[] TIMES = {0, 15, 60, 240, 720, 1440};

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
        final boolean asks = Box.wanted() && Box.hasPassword();
        final int problem = Vault.problem();
        final boolean sealed = Vault.on() && Vault.hasKey() && problem == Vault.FINE, restart = Vault.needsRestart() || Box.needsRestart();
        final StringBuilder now = new StringBuilder(t(sealed ? "guide.sealed" : "guide.open"));
        if (sealed && Box.supported()) {
            now.append('\n').append(t(Box.active() && Box.hasPassword() && !Box.failed() ? "guide.locked" : "guide.noPassword"));
        }
        if (problem != Vault.FINE) {
            now.append("\n⚠️ ").append(t(problem == Vault.NO_SPACE ? "vault.space" : "vault.failed"));
        }
        if (Box.failed()) {
            now.append("\n⚠️ ").append(t("box.failed"));
        }
        if (restart) {
            now.append("\n").append(t("guide.pending"));
        }
        items.add(UItem.asHeader(t("guide.now")));
        items.add(UItem.asShadow(now.toString()));
        if (restart) {
            items.add(UItem.asButton(RESTART, t("vault.restart")).accent());
            items.add(UItem.asShadow(null));
        }
        items.add(UItem.asHeader(t("guide.one")));
        items.add(UItem.asCheck(SEAL, t("vault.seal")).setChecked(Vault.wanted()));
        items.add(UItem.asShadow(t("guide.oneNote")));
        if (Box.supported()) {
            items.add(UItem.asHeader(t("guide.two")));
            items.add(UItem.asCheck(PASSWORD, t("box.on")).setChecked(asks));
            if (asks) {
                items.add(UItem.asButton(CHANGE, t("box.change")));
                items.add(UItem.asButton(IDLE, t("box.idle"), time(Box.idle())));
            }
            items.add(UItem.asShadow(t("guide.twoNote")));
        }
        items.add(UItem.asHeader(t("guide.three")));
        items.add(UItem.asCheck(MEMORY, t("vault.memory")).setChecked(Vault.memoryWanted()));
        if (Box.hasChip()) {
            items.add(UItem.asCheck(CHIP, t("box.chip")).setChecked(Box.wanted() && Box.inChip()));
        }
        items.add(UItem.asShadow(t("guide.threeNote")));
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
        if ((item.id == PASSWORD || item.id == CHIP || item.id == MEMORY) && !Vault.wanted()) {
            explain(t("guide.sealFirst", t("vault.seal")));
        } else if ((item.id == PASSWORD || item.id == CHIP) && !Box.exists() && (!Vault.on() || !Vault.hasKey())) {
            explain(Vault.on() ? t("vault.failed") : t("guide.restartFirst", t("vault.restart")));
        } else if (item.id == PASSWORD) {
            onPassword();
        } else if (item.id == CHANGE) {
            askPassword(t("box.change"), null, false, old -> askPassword(t("box.change"), t("box.onText"), true, typed -> create(typed, Box.inChip())));
        } else if (item.id == IDLE) {
            onIdle();
        } else if (item.id == CHIP) {
            onChip();
        } else if (item.id == SEAL) {
            if (Vault.wanted() && Box.exists()) {
                error(t("box.first"));
            } else if (Vault.wanted()) {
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

    private static String time(int minutes) {
        return minutes == 0 ? t("box.never") : minutes < 60 ? LocaleController.formatPluralString("Minutes", minutes) : LocaleController.formatPluralString("Hours", minutes / 60);
    }

    private void explain(String text) {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(t("vault.title"))
                .setMessage(text)
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    private void error(String text) {
        BulletinFactory.of(this).createSimpleBulletin(R.raw.error, text).show();
    }

    private void onPassword() {
        final boolean chip = Box.wanted() && Box.inChip();
        if (!Box.wanted() || !Box.hasPassword()) {
            askPassword(t("box.on"), t("box.onText"), true, typed -> create(typed, chip));
            return;
        }
        askPassword(t("box.on"), t("box.offText"), false, typed -> {
            if (chip) {
                create(null, true);
            } else {
                Box.leave();
                update();
            }
        });
    }

    private void onChip() {
        final boolean chip = Box.wanted() && Box.inChip();
        if (Box.wanted() && Box.hasPassword()) {
            askPassword(t("box.chip"), chip ? null : t("box.chipText"), false, typed -> create(typed, !chip));
        } else if (chip) {
            Box.leave();
            update();
        } else {
            ask(t("box.chip"), t("box.chipText"), () -> create(null, true));
        }
    }

    private void onIdle() {
        final CharSequence[] names = new CharSequence[TIMES.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = time(TIMES[i]);
        }
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(t("box.idle"))
                .setItems(names, (dialog, which) -> {
                    Box.setIdle(TIMES[which]);
                    Gate.watch();
                    update();
                })
                .create());
    }

    private interface Work {
        String run();
    }

    private void work(Work work, Runnable done) {
        final AlertDialog progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        progress.show();
        new Thread(() -> {
            final String problem = work.run();
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    progress.dismiss();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                if (isFinishing() || getParentActivity() == null || Duress.isActive()) {
                    return;
                }
                if (problem != null) {
                    error(problem);
                } else {
                    done.run();
                }
                update();
            });
        }).start();
    }

    private void create(String password, boolean chip) {
        work(() -> {
            try {
                Box.create(password, chip);
                return null;
            } catch (Throwable e) {
                FileLog.e(e);
                return t(chip ? "box.noChip" : "box.failed");
            }
        }, Gate::watch);
    }

    private EditTextBoldCursor field(LinearLayout page, String hint) {
        final EditTextBoldCursor field = new EditTextBoldCursor(page.getContext());
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHint(hint);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setSaveEnabled(false);
        field.setBackground(Theme.createEditTextDrawable(page.getContext(), true));
        page.addView(field, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 24, 4, 24, 8));
        return field;
    }

    private void askPassword(String title, String text, boolean makes, Utilities.Callback<String> done) {
        final Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final LinearLayout page = new LinearLayout(context);
        page.setOrientation(LinearLayout.VERTICAL);
        final EditTextBoldCursor first = field(page, t(makes ? "box.password" : "box.current")), second = makes ? field(page, t("box.repeat")) : null;
        final AlertDialog.Builder builder = new AlertDialog.Builder(context).setTitle(title).setView(page);
        if (text != null) {
            builder.setMessage(text);
        }
        final AlertDialog dialog = builder
                .setPositiveButton(LocaleController.getString(R.string.OK), (d, w) -> {
                    AndroidUtilities.hideKeyboard(first);
                    final String typed = first.getText().toString(), again = makes ? second.getText().toString() : typed;
                    d.dismiss();
                    if (makes) {
                        final String weak = Backup.weakness(typed);
                        if (weak != null) {
                            error(t(weak));
                        } else if (!Backup.cleanPassword(typed).equals(Backup.cleanPassword(again))) {
                            error(t("box.differ"));
                        } else if (SharedConfig.checkPasscode(typed) || Duress.matches(typed)) {
                            error(t("box.same"));
                        } else {
                            done.run(typed);
                        }
                    } else {
                        work(() -> Box.check(typed) ? null : t("box.wrong"), () -> done.run(typed));
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(first))
                .create();
        showDialog(dialog);
        first.requestFocus();
        AndroidUtilities.runOnUIThread(() -> AndroidUtilities.showKeyboard(first), 300);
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
