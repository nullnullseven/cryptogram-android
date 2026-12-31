package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.CacheControlActivity;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class BackupActivity extends UniversalFragment {

    static final int ENABLE = 1, TO_FILE = 4;
    private static final int NOW = 2, AUTO = 3, SHOW_CODE = 5, RESTORE = 6, DELETE_ALL = 7, WIPE = 8, TELEGRAM_CACHE = 9, CHANGE = 11, CHECK = 12, MONTHLY = 13, PHONES = 14, GROUP = 1000;
    private static final int SAVE_REQUEST = 7301, OPEN_REQUEST = 7302, FOLDER_REQUEST = 7303;

    private Backups.Sizes sizes;
    private final List<Long> groups = new ArrayList<>();
    private Backups.Copy toSave;
    private AlertDialog progress;
    private int first;

    public BackupActivity() {
        this(0);
    }

    BackupActivity(int first) {
        this.first = first;
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        final int action = first;
        first = 0;
        if (action == 0) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (getParentActivity() == null || isFinished || isPaused || Duress.covered()) {
                return;
            }
            if (action == ENABLE && Backups.secret(currentAccount) == null) {
                enable();
            } else if (action == TO_FILE && Backups.secret(currentAccount) != null) {
                saveToFile();
            }
        }, 250);
    }

    @Override
    public boolean onFragmentCreate() {
        if (Duress.isActive() || Groups.crypto(currentAccount) == null) {
            return false;
        }
        measure();
        return super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        if (toSave != null) {
            toSave.file.delete();
        }
    }

    @Override
    protected CharSequence getTitle() {
        return t("copy.title");
    }

    private void measure() {
        Backups.measure(currentAccount, (result, error) -> {
            sizes = result;
            update();
        });
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        Backup.Secret secret = Backups.secret(currentAccount);
        boolean ready = secret != null;
        items.add(UItem.asHeader(t("copy.header")));
        if (ready) {
            long last = Backups.lastTime(currentAccount);
            if (Backups.phoneAvailable()) {
                items.add(UItem.asButton(NOW, t("copy.now"), Backups.isSending(currentAccount) ? t("copy.preparing") : last == 0 ? t("copy.never") : LocaleController.formatDateAudio(last / 1000, true)));
                items.add(UItem.asCheck(AUTO, t("copy.daily")).setChecked(Backups.isAuto(currentAccount)));
            }
            items.add(UItem.asButton(TO_FILE, t("copy.elsewhere")));
            items.add(UItem.asCheck(MONTHLY, t("hint.monthly")).setChecked(BackupHints.monthly(currentAccount)));
            if (secret.isPassword()) {
                items.add(UItem.asButton(CHECK, t("copy.check")));
                items.add(UItem.asButton(CHANGE, t("copy.change")));
            } else {
                items.add(UItem.asButton(SHOW_CODE, t("copy.showCode")));
                items.add(UItem.asButton(CHANGE, t("copy.toPassword")));
            }
        } else {
            items.add(UItem.asButton(ENABLE, t("copy.enable")).accent());
        }
        items.add(UItem.asShadow(t("copy.note")));

        items.add(UItem.asButton(PHONES, t("phones.title")));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(t("copy.restoreHeader")));
        items.add(UItem.asButton(RESTORE, t("copy.restore")));
        items.add(UItem.asShadow(t("copy.restoreNote")));

        items.add(UItem.asHeader(t("copy.space")));
        groups.clear();
        if (sizes != null) {
            for (Map.Entry<Long, Long> e : sizes.groups.entrySet()) {
                if (Hidden.hides(currentAccount, e.getKey())) {
                    continue;
                }
                TLRPC.Chat chat = e.getKey() < 0 ? MessagesController.getInstance(currentAccount).getChat(-e.getKey()) : null;
                TLRPC.User user = e.getKey() > 0 ? MessagesController.getInstance(currentAccount).getUser(e.getKey()) : null;
                String title = user != null ? UserObject.getUserName(user) : chat != null ? chat.title : e.getKey() > 0 ? t("copy.personal") : t("copy.group");
                items.add(UItem.asButton(GROUP + groups.size(), title, AndroidUtilities.formatFileSize(e.getValue())));
                groups.add(e.getKey());
            }
        }
        items.add(UItem.asButton(DELETE_ALL, t("copy.deleteAll"), sizes == null ? "…" : AndroidUtilities.formatFileSize(sizes.total)));
        items.add(UItem.asShadow(t("copy.deleteNote")));
        if (ready && Backups.phoneAvailable()) {
            items.add(UItem.asButton(WIPE, t("copy.wipe")).red());
            items.add(UItem.asShadow(t("copy.wipeNote")));
        }
        items.add(UItem.asButton(TELEGRAM_CACHE, t("copy.cache")));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (getParentActivity() == null) {
            return;
        }
        switch (item.id) {
            case ENABLE:
                enable();
                break;
            case NOW:
                sendNow();
                break;
            case AUTO:
                Backups.setAuto(currentAccount, !Backups.isAuto(currentAccount));
                update();
                break;
            case MONTHLY:
                BackupHints.setMonthly(currentAccount, !BackupHints.monthly(currentAccount));
                update();
                break;
            case TO_FILE:
                saveToFile();
                break;
            case SHOW_CODE:
                askPasscode(() -> {
                    Backup.Secret secret = Backups.secret(currentAccount);
                    showCode(secret == null ? null : secret.code, t("copy.yourCode"), LocaleController.getString(R.string.Close), null);
                });
                break;
            case CHANGE:
                askPasscode(() -> newPassword("", ""));
                break;
            case CHECK:
                confirmSecret(t("copy.checkTitle"), t("copy.checkText"), () -> message(t("copy.right"), t("copy.rightText"), null));
                break;
            case PHONES:
                presentFragment(new Phones());
                break;
            case RESTORE:
                restore();
                break;
            case DELETE_ALL:
                deleteFiles(0, t("copy.deleteAllTitle"), t("copy.deleteAllText"));
                break;
            case WIPE:
                wipe();
                break;
            case TELEGRAM_CACHE:
                presentFragment(new CacheControlActivity());
                break;
            default:
                if (item.id >= GROUP && item.id - GROUP < groups.size()) {
                    deleteFiles(groups.get(item.id - GROUP), t("copy.deleteChatTitle"), TextUtils.isEmpty(item.text) ? "" : t("copy.chat", item.text));
                }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private void enable() {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(t("before.title"))
                .setMessage(t("before.text"))
                .setPositiveButton(t("before.yes"), (d, w) -> {
                    BackupHints.askAgain(currentAccount);
                    AndroidUtilities.runOnUIThread(this::restore, 200);
                })
                .setNegativeButton(t("before.no"), (d, w) -> AndroidUtilities.runOnUIThread(this::enableNew, 200))
                .create());
    }

    private void enableNew() {
        if (getParentActivity() == null) {
            return;
        }
        Backup.Secret other = Backups.secretOfOtherAccount(currentAccount);
        if (other != null) {
            Backups.setSecret(currentAccount, other);
            update();
            message(t("copy.on"), t(other.isPassword() ? "copy.samePassword" : "copy.sameCode"), this::sendNow);
            return;
        }
        newPassword("", "");
    }

    private void newPassword(String problem, String typedBefore) {
        if (getParentActivity() == null) {
            return;
        }
        boolean change = Backups.secret(currentAccount) != null;
        EditTextBoldCursor[] fields = new EditTextBoldCursor[2];
        View view = passwordFields(fields, t("copy.password"), t("copy.again"));
        fields[0].setText(typedBefore);
        fields[0].setSelection(fields[0].length());
        secret(new AlertDialog.Builder(getParentActivity())
                .setTitle(change ? t("copy.newPassword") : t("copy.choosePassword"))
                .setMessage((problem.isEmpty() ? "" : problem + "\n\n") + t("copy.passwordHelp") + (change ? " " + t("copy.oldCopies") : ""))
                .setView(view)
                .setPositiveButton(LocaleController.getString(R.string.Done), (d, w) -> {
                    String password = fields[0].getText().toString(), again = fields[1].getText().toString();
                    hide(fields);
                    String weak = Backup.weakness(password);
                    if (weak == null && SharedConfig.passcodeHash.length() > 0 && (SharedConfig.checkPasscode(password) || Duress.matches(password))) {
                        weak = "weak.passcode";
                    }
                    if (weak == null && !Backup.cleanPassword(password).equals(Backup.cleanPassword(again))) {
                        weak = "weak.mismatch";
                    }
                    if (weak != null) {
                        String text = t(weak);
                        AndroidUtilities.runOnUIThread(() -> newPassword(text, password), 200);
                        return;
                    }
                    busy(true);
                    Backups.makePassword(password, (made, error) -> {
                        busy(false);
                        if (error != null) {
                            message(t("copy.failed"), error, null);
                            return;
                        }
                        use(made);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> hide(fields))
                .setNeutralButton(t("code.paper"), (d, w) -> {
                    hide(fields);
                    AndroidUtilities.runOnUIThread(this::newCode, 200);
                }));
    }

    private void use(Backup.Secret made) {
        List<Integer> others = Backups.secret(currentAccount) == null ? new ArrayList<>() : Backups.otherAccounts(currentAccount);
        Backups.setSecret(currentAccount, made);
        update();
        if (others.isEmpty()) {
            sendNow();
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (getParentActivity() == null || isFinished || Duress.covered()) {
                sendNow();
                return;
            }
            boolean[] all = new boolean[1];
            AlertDialog dialog = new AlertDialog.Builder(getParentActivity())
                    .setTitle(t("copy.allTitle"))
                    .setMessage(t("copy.allText", names(others)))
                    .setPositiveButton(t("copy.all"), (d, w) -> {
                        all[0] = true;
                        busy(true);
                        Backups.changeOthers(others, made, (failed, error) -> {
                            busy(false);
                            if (failed.isEmpty()) {
                                sendNow();
                            } else {
                                message(t("copy.failed"), t("copy.allFailed", names(failed)), this::sendNow);
                            }
                        });
                    })
                    .setNegativeButton(t("copy.onlyThis"), null)
                    .create();
            dialog.setCanceledOnTouchOutside(false);
            if (showDialog(dialog, d -> {
                if (!all[0]) {
                    sendNow();
                }
            }) == null) {
                sendNow();
            }
        }, 250);
    }

    private static String names(List<Integer> accounts) {
        StringBuilder names = new StringBuilder();
        for (int account : accounts) {
            names.append(names.length() == 0 ? "" : ", ").append(UserObject.getUserName(UserConfig.getInstance(account).getCurrentUser()));
        }
        return names.toString();
    }

    private void newCode() {
        String code = Backup.newCode();
        showCode(code, t("code.write"), t("code.written"), () -> checkPaper(code, t("code.enter"), ""));
    }

    private static void hide(EditTextBoldCursor[] fields) {
        for (EditTextBoldCursor field : fields) {
            AndroidUtilities.hideKeyboard(field);
        }
    }

    private View passwordFields(EditTextBoldCursor[] fields, String... hints) {
        android.widget.LinearLayout layout = new android.widget.LinearLayout(getParentActivity());
        layout.setOrientation(android.widget.LinearLayout.VERTICAL);
        for (int i = 0; i < fields.length; i++) {
            FrameLayout frame = new FrameLayout(getParentActivity());
            fields[i] = field(frame, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, hints[i], i == 0);
            layout.addView(frame, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        TextView show = new TextView(getParentActivity());
        show.setText(t("copy.showPassword"));
        show.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        show.setTextColor(Theme.getColor(Theme.key_dialogTextLink));
        show.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(10), AndroidUtilities.dp(24), AndroidUtilities.dp(10));
        boolean[] visible = new boolean[1];
        show.setOnClickListener(v -> {
            visible[0] = !visible[0];
            show.setText(visible[0] ? t("copy.hidePassword") : t("copy.showPassword"));
            for (EditTextBoldCursor field : fields) {
                field.setTransformationMethod(visible[0] ? null : android.text.method.PasswordTransformationMethod.getInstance());
                field.setSelection(field.length());
            }
        });
        layout.addView(show, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        return layout;
    }

    private void askPassword(String title, String text, Utilities.Callback<String> callback) {
        askPassword(title, text, callback, null);
    }

    private void askPassword(String title, String text, Utilities.Callback<String> callback, Runnable byCode) {
        if (getParentActivity() == null) {
            return;
        }
        EditTextBoldCursor[] fields = new EditTextBoldCursor[1];
        View view = passwordFields(fields, t("copy.copyPassword"));
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity()).setTitle(title).setMessage(text).setView(view)
                .setPositiveButton(LocaleController.getString(R.string.Done), (d, w) -> {
                    hide(fields);
                    if (fields[0].length() > 0) {
                        callback.run(fields[0].getText().toString());
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> hide(fields));
        if (byCode != null) {
            builder.setNeutralButton(t("restore.code"), (d, w) -> {
                hide(fields);
                AndroidUtilities.runOnUIThread(byCode, 200);
            });
        }
        secret(builder);
    }

    private void confirmSecret(String title, String text, Runnable next) {
        Backup.Secret secret = Backups.secret(currentAccount);
        if (secret == null) {
            return;
        }
        if (!secret.isPassword()) {
            askCode(title, text, typed -> {
                if (typed.equals(secret.code)) {
                    next.run();
                } else {
                    message(t("code.mismatch"), t("code.mismatchText"), null);
                }
            });
            return;
        }
        askPassword(title, text, typed -> {
            busy(true);
            Backups.checkPassword(secret, typed, (ok, error) -> {
                busy(false);
                if (error != null) {
                    message(t("copy.failed"), error, null);
                } else if (ok) {
                    next.run();
                } else {
                    message(t("copy.wrongPassword"), t("copy.wrongPasswordText"), null);
                }
            });
        });
    }

    private void checkPaper(String code, String text, String typedBefore) {
        askCode(t("code.check"), text, typedBefore, typed -> {
            if (!code.equals(typed)) {
                StringBuilder wrong = new StringBuilder();
                for (int i = 0; i < code.length(); i += GROUP_DIGITS) {
                    if (!code.regionMatches(i, typed, i, GROUP_DIGITS)) {
                        wrong.append(wrong.length() == 0 ? "" : ", ").append(i / GROUP_DIGITS + 1);
                    }
                }
                AndroidUtilities.runOnUIThread(() -> checkPaper(code, t("code.wrong", wrong), typed), 200);
                return;
            }
            use(Backup.Secret.ofCode(code));
        });
    }

    private static final int GROUP_DIGITS = 5;

    private View grid(TextView[] cells) {
        android.widget.LinearLayout rows = new android.widget.LinearLayout(getParentActivity());
        rows.setOrientation(android.widget.LinearLayout.VERTICAL);
        rows.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        android.widget.LinearLayout row = null;
        for (int i = 0; i < cells.length; i++) {
            if (i % 2 == 0) {
                row = new android.widget.LinearLayout(getParentActivity());
                rows.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 4));
            }
            TextView number = new TextView(getParentActivity());
            number.setText((i + 1) + ".");
            number.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            number.setTextColor(Theme.getColor(Theme.key_dialogTextHint));
            number.setGravity(Gravity.CENTER);
            row.addView(number, LayoutHelper.createLinear(24, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
            cells[i].setTypeface(android.graphics.Typeface.MONOSPACE);
            cells[i].setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22);
            cells[i].setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            cells[i].setGravity(Gravity.CENTER);
            cells[i].setSingleLine(true);
            row.addView(cells[i], LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));
        }
        FrameLayout frame = new FrameLayout(getParentActivity());
        frame.addView(rows, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 16, 8, 24, 8));
        return frame;
    }

    private void showCode(String code, String title, String button, Runnable next) {
        if (code == null || getParentActivity() == null) {
            return;
        }
        TextView[] cells = new TextView[code.length() / GROUP_DIGITS];
        for (int i = 0; i < cells.length; i++) {
            cells[i] = new TextView(getParentActivity());
            cells[i].setText(code.substring(i * GROUP_DIGITS, (i + 1) * GROUP_DIGITS));
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity())
                .setTitle(title)
                .setMessage(t("code.help"))
                .setView(grid(cells))
                .setPositiveButton(button, (d, w) -> {
                    if (next != null) {
                        next.run();
                    }
                });
        if (next != null) {
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        }
        secret(builder);
    }

    private void secret(AlertDialog.Builder builder) {
        secret(this, builder);
    }

    private static void secret(BaseFragment screen, AlertDialog.Builder builder) {
        AlertDialog dialog = builder.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        dialog.setCanceledOnTouchOutside(false);
        screen.showDialog(dialog);
    }

    private static EditTextBoldCursor field(FrameLayout frame, int inputType, String hint) {
        return field(frame, inputType, hint, true);
    }

    private static EditTextBoldCursor field(FrameLayout frame, int inputType, String hint, boolean focus) {
        EditTextBoldCursor edit = new EditTextBoldCursor(frame.getContext());
        edit.setInputType(inputType);
        edit.setHint(hint);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        edit.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        edit.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        edit.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        edit.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        frame.addView(edit, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 6, 24, 6));
        if (focus) {
            edit.requestFocus();
            AndroidUtilities.runOnUIThread(() -> AndroidUtilities.showKeyboard(edit), 300);
        }
        return edit;
    }

    private void askCode(String title, String text, Utilities.Callback<String> callback) {
        askCode(title, text, "", callback);
    }

    private void askCode(String title, String text, String typedBefore, Utilities.Callback<String> callback) {
        if (getParentActivity() == null) {
            return;
        }
        EditTextBoldCursor[] cells = new EditTextBoldCursor[Backup.CODE_LENGTH / GROUP_DIGITS];
        boolean[] moving = new boolean[1];
        for (int i = 0; i < cells.length; i++) {
            int index = i;
            EditTextBoldCursor cell = cells[i] = new EditTextBoldCursor(getParentActivity());
            cell.setInputType(InputType.TYPE_CLASS_PHONE);
            cell.setHint("·····");
            cell.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
            cell.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
            cell.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            cell.addTextChangedListener(new android.text.TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {}

                @Override
                public void afterTextChanged(android.text.Editable s) {
                    if (moving[0]) {
                        return;
                    }
                    moving[0] = true;
                    fill(cells, index, s.toString(), cell.getSelectionStart());
                    moving[0] = false;
                }
            });
            cell.setOnKeyListener((v, key, event) -> {
                if (key != android.view.KeyEvent.KEYCODE_DEL || event.getAction() != android.view.KeyEvent.ACTION_DOWN || cell.length() > 0 || index == 0) {
                    return false;
                }
                EditTextBoldCursor previous = cells[index - 1];
                previous.requestFocus();
                if (previous.length() > 0) {
                    previous.getText().delete(previous.length() - 1, previous.length());
                }
                previous.setSelection(previous.length());
                return true;
            });
        }
        View grid = grid(cells);
        moving[0] = true;
        for (int i = 0; i * GROUP_DIGITS < typedBefore.length() && i < cells.length; i++) {
            cells[i].setText(typedBefore.substring(i * GROUP_DIGITS, Math.min(typedBefore.length(), (i + 1) * GROUP_DIGITS)).trim());
        }
        moving[0] = false;
        EditTextBoldCursor first = cells[0];
        for (int i = cells.length - 1; i >= 0; i--) {
            if (cells[i].length() < GROUP_DIGITS) {
                first = cells[i];
            }
        }
        EditTextBoldCursor start = first;
        start.requestFocus();
        start.setSelection(start.length());
        AndroidUtilities.runOnUIThread(() -> AndroidUtilities.showKeyboard(start), 300);
        secret(new AlertDialog.Builder(getParentActivity()).setTitle(title).setMessage(text).setView(grid)
                .setPositiveButton(LocaleController.getString(R.string.Done), (d, w) -> {
                    StringBuilder typed = new StringBuilder();
                    StringBuilder unfinished = new StringBuilder();
                    for (int i = 0; i < cells.length; i++) {
                        typed.append(String.format("%-" + GROUP_DIGITS + "s", cells[i].getText()));
                        if (cells[i].length() != GROUP_DIGITS) {
                            unfinished.append(unfinished.length() == 0 ? "" : ", ").append(i + 1);
                        }
                        AndroidUtilities.hideKeyboard(cells[i]);
                    }
                    String code = unfinished.length() > 0 ? null : Backup.cleanCode(typed.toString());
                    if (code == null) {
                        AndroidUtilities.runOnUIThread(() -> askCode(title, t("code.unfinished", unfinished), typed.toString(), callback), 200);
                    } else {
                        callback.run(code);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> {
                    for (EditTextBoldCursor cell : cells) {
                        AndroidUtilities.hideKeyboard(cell);
                    }
                }));
    }

    private static void fill(EditTextBoldCursor[] cells, int index, String raw, int cursor) {
        String digits = digits(raw);
        int position = digits(raw.substring(0, Math.max(0, Math.min(cursor, raw.length())))).length();
        if (digits.length() <= GROUP_DIGITS) {
            if (!digits.equals(raw)) {
                cells[index].setText(digits);
                cells[index].setSelection(position);
            }
            if (digits.length() == GROUP_DIGITS && position == GROUP_DIGITS && index + 1 < cells.length) {
                cells[index + 1].requestFocus();
                cells[index + 1].setSelection(cells[index + 1].length());
            }
            return;
        }
        int last = index;
        for (int i = index; i < cells.length && (i - index) * GROUP_DIGITS < digits.length(); i++) {
            int from = (i - index) * GROUP_DIGITS;
            String part = digits.substring(from, Math.min(digits.length(), from + GROUP_DIGITS));
            if (i > index && part.length() < GROUP_DIGITS && cells[i].length() > 0) {
                break;
            }
            cells[i].setText(part);
            last = i;
        }
        if (cells[last].length() == GROUP_DIGITS && last + 1 < cells.length) {
            last++;
        }
        cells[last].requestFocus();
        cells[last].setSelection(cells[last].length());
    }

    private static String digits(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            int digit = Character.digit(text.charAt(i), 10);
            if (digit >= 0) {
                out.append((char) ('0' + digit));
            }
        }
        return out.toString();
    }

    private void askPasscode(Runnable next) {
        askPasscode(this, next);
    }

    static void askPasscode(BaseFragment screen, Runnable next) {
        if (screen.getParentActivity() == null) {
            return;
        }
        if (SharedConfig.passcodeHash.length() == 0) {
            next.run();
            return;
        }
        if (SharedConfig.passcodeRetryInMs > 0) {
            Phones.message(screen, t("pass.tooMany"), t("pass.tooManyText"));
            return;
        }
        FrameLayout frame = new FrameLayout(screen.getParentActivity());
        EditTextBoldCursor edit = field(frame, SharedConfig.passcodeType == SharedConfig.PASSCODE_TYPE_PIN
                ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, t("pass.hint"));
        secret(screen, new AlertDialog.Builder(screen.getParentActivity()).setTitle(t("pass.title")).setView(frame)
                .setPositiveButton(LocaleController.getString(R.string.Done), (d, w) -> {
                    AndroidUtilities.hideKeyboard(edit);
                    if (Duress.confirm(edit.getText().toString())) {
                        SharedConfig.badPasscodeTries = 0;
                        SharedConfig.saveConfig();
                        AndroidUtilities.runOnUIThread(next, 200);
                    } else {
                        SharedConfig.increaseBadPasscodeTries();
                        AndroidUtilities.runOnUIThread(() -> Phones.message(screen, t("pass.wrong"), ""), 250);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(edit)));
    }

    private void sendNow() {
        if (!Backups.phoneAvailable()) {
            saveToFile();
            return;
        }
        Backups.save(currentAccount, false, (copy, error) -> {
            update();
            message(error == null ? t("copy.ready") : t("copy.notMade"), error == null ? t("copy.readyText", copy.texts.size(), AndroidUtilities.formatFileSize(copy.size)) + (copy.texts.isEmpty() ? "\n\n" + t("copy.readyEmpty") : "") : error, null);
        });
        update();
    }

    private void wipe() {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(t("wipe.title"))
                .setMessage(t("wipe.text"))
                .setPositiveButton(LocaleController.getString(R.string.Continue), (d, w) -> AndroidUtilities.runOnUIThread(() ->
                        confirmSecret(t("wipe.check"), t("wipe.checkText"), () -> {
                            busy(true);
                            Backups.save(currentAccount, true, (copy, error) -> {
                                if (error != null) {
                                    busy(false);
                                    update();
                                    message(t("copy.failed"), error, null);
                                    return;
                                }
                                Backups.deleteFiles(currentAccount, 0, (freed, e) -> {
                                    busy(false);
                                    closeChats();
                                    measure();
                                    message(t("copy.done"), t("wipe.done", copy.texts.size(), AndroidUtilities.formatFileSize(freed)), null);
                                });
                            });
                        }), 200))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void deleteFiles(long group, String title, String text) {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(title)
                .setMessage(text + " " + t("copy.deleteKeeps"))
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> Backups.deleteFiles(currentAccount, group, (freed, error) -> {
                    closeChats();
                    measure();
                    message(t("copy.done"), t("copy.freed", AndroidUtilities.formatFileSize(freed)), null);
                }))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void saveToFile() {
        busy(true);
        Backups.create(currentAccount, (copy, error) -> {
            busy(false);
            if (error != null || getParentActivity() == null) {
                message(t("copy.notMade"), error, null);
                return;
            }
            if (toSave != null) {
                toSave.file.delete();
            }
            toSave = copy;
            try {
                startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, copy.file.getName()), SAVE_REQUEST);
            } catch (Exception e) {
                FileLog.e(e);
                message(t("copy.notMade"), t("copy.noFiles"), null);
            }
        });
    }

    private void restore() {
        if (getParentActivity() == null) {
            return;
        }
        boolean here = Backups.hasOnPhone();
        List<CharSequence> places = new ArrayList<>(java.util.Arrays.asList(t("restore.folder"), t("restore.choose")));
        if (here) {
            places.add(t("restore.phone"));
        }
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(t("restore.from"))
                .setItems(places.toArray(new CharSequence[0]), (d, index) -> {
                    if (index == 2) {
                        restore(Backups.phoneFiles());
                        return;
                    }
                    final boolean folder = index == 0;
                    try {
                        AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(ApplicationLoader.applicationContext, t(folder ? "restore.folderMark" : "restore.mark"), android.widget.Toast.LENGTH_LONG).show());
                        Intent intent = folder ? new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                                : new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        if (android.os.Build.VERSION.SDK_INT >= 26) {
                            intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                                    android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/Backup"));
                        }
                        startActivityForResult(intent, folder ? FOLDER_REQUEST : OPEN_REQUEST);
                    } catch (Exception e) {
                        FileLog.e(e);
                        message(t("copy.failed"), t("copy.noFiles"), null);
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void restore(List<Backups.Opener> files) {
        restore(files, Backups.keyring(currentAccount, null, null), false);
    }

    private void askAndRestore(List<Backups.Opener> files, boolean password, boolean code, boolean wrong) {
        if (password) {
            askPassword(t("copy.copyPassword"), wrong ? t("restore.passwordAgain") : t("restore.password"),
                    typed -> restore(files, Backups.keyring(currentAccount, null, typed), true),
                    code ? () -> askAndRestore(files, false, true, false) : null);
        } else {
            askCode(t("restore.code"), wrong ? t("restore.codeAgain") : t("restore.codeText"),
                    typed -> restore(files, Backups.keyring(currentAccount, typed, null), true));
        }
    }

    private void restore(List<Backups.Opener> files, Backup.Keyring keys, boolean typed) {
        busy(true);
        Backups.Done<Backups.Restored> done = (result, error) -> {
            busy(false);
            if (error != null) {
                if (result != null && result.otherCode > 0) {
                    uncovered(() -> askAndRestore(files, result.needPassword, result.needCode, typed), 250);
                } else {
                    message(t("copy.failed"), error, null);
                }
                return;
            }
            closeChats();
            measure();
            String date = LocaleController.formatDateAudio(result.time / 1000, true);
            message(t(result.added > 0 ? "restore.done" : "restore.nothing"), (result.added > 0 ? t("restore.added", result.added, date)
                    : result.texts.isEmpty() ? t("restore.emptyCopy", date) : t("restore.nothingText", result.texts.size(), date))
                    + (result.failed > 0 ? "\n\n" + t("restore.unread", result.failed) : "")
                    + (result.otherCode > 0 ? "\n\n" + t("restore.others", result.otherCode) : "")
                    + "\n\n" + t("restore.newPhone"), null, result.otherCode > 0 ? () -> askAndRestore(files, result.needPassword, result.needCode, false) : null);
        };
        Backups.restoreFromFiles(currentAccount, keys, files, done);
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        Uri uri = resultCode == Activity.RESULT_OK && data != null ? data.getData() : null;
        if (requestCode == FOLDER_REQUEST && uri != null) {
            busy(true);
            Backups.find(uri, (files, error) -> {
                busy(false);
                if (error != null) {
                    message(t("copy.failed"), t("restore.emptyFolder"), null);
                } else {
                    uncovered(() -> restore(files), 300);
                }
            });
        } else if (requestCode == OPEN_REQUEST && resultCode == Activity.RESULT_OK && data != null) {
            List<Backups.Opener> files = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    files.add(Backups.opener(data.getClipData().getItemAt(i).getUri()));
                }
            } else if (uri != null) {
                files.add(Backups.opener(uri));
            }
            if (!files.isEmpty()) {
                uncovered(() -> restore(files), 300);
            }
        } else if (requestCode == SAVE_REQUEST && toSave != null) {
            Backups.Copy copy = toSave;
            toSave = null;
            if (uri == null) {
                copy.file.delete();
                return;
            }
            busy(true);
            Utilities.globalQueue.postRunnable(() -> {
                boolean ok = false;
                if (Backups.isTaken(Backups.opener(uri))) {
                    copy.file.delete();
                    AndroidUtilities.runOnUIThread(() -> {
                        busy(false);
                        message(t("file.notSaved"), t("file.taken"), null);
                    });
                    return;
                }
                try {
                    try (InputStream in = new FileInputStream(copy.file);
                         OutputStream out = ApplicationLoader.applicationContext.getContentResolver().openOutputStream(uri, "w")) {
                        byte[] buffer = new byte[1 << 16];
                        for (int n; (n = in.read(buffer)) > 0; ) {
                            out.write(buffer, 0, n);
                        }
                    }
                    ok = Backups.same(() -> new FileInputStream(copy.file), Backups.opener(uri));
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                copy.file.delete();
                boolean result = ok;
                AndroidUtilities.runOnUIThread(() -> {
                    busy(false);
                    if (result) {
                        BackupHints.startMonth(currentAccount);
                    }
                    message(result ? t("file.saved") : t("file.notSaved"), result ? t("file.savedText", copy.texts.size()) : t("file.broken"), null);
                });
            });
        }
    }

    private void closeChats() {
        if (getParentLayout() == null) {
            return;
        }
        for (BaseFragment fragment : new ArrayList<>(getParentLayout().getFragmentStack())) {
            if (fragment != this && fragment instanceof ChatActivity && Groups.isLocked(fragment.getCurrentAccount(), ((ChatActivity) fragment).getDialogId())) {
                fragment.removeSelfFromStack();
            }
        }
    }

    private void busy(boolean value) {
        if (progress != null) {
            progress.dismiss();
            progress = null;
        }
        if (value && getParentActivity() != null) {
            progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
            progress.setCanCancel(true);
            progress.showDelayed(200);
        }
    }

    private void uncovered(Runnable action, long delay) {
        AndroidUtilities.runOnUIThread(() -> {
            if (getParentActivity() == null || isFinished || Duress.isActive()) {
                return;
            }
            if (Duress.covered()) {
                uncovered(action, 250);
                return;
            }
            action.run();
        }, delay);
    }

    private void message(String title, String text, Runnable next) {
        message(title, text, next, null);
    }

    private void message(String title, String text, Runnable next, Runnable otherCode) {
        uncovered(() -> {
            AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity()).setTitle(title).setMessage(text)
                    .setPositiveButton(t("copy.ok"), (d, w) -> {
                        if (next != null) {
                            AndroidUtilities.runOnUIThread(next, 200);
                        }
                    });
            if (otherCode != null) {
                builder.setNegativeButton(t("restore.openOthers"), (d, w) -> AndroidUtilities.runOnUIThread(otherCode, 200));
            }
            showDialog(builder.create());
        }, 250);
    }
}
