package org.cryptogram;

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
import org.telegram.messenger.SharedConfig;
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

/** Backup, restoring, and cleaning of the phone. Never opens under the second passcode. */
public class BackupActivity extends UniversalFragment {

    private static final int ENABLE = 1, NOW = 2, AUTO = 3, TO_FILE = 4, SHOW_CODE = 5, RESTORE = 6, DELETE_ALL = 7, WIPE = 8, TELEGRAM_CACHE = 9, WHERE = 10, CHANGE = 11, CHECK = 12, GROUP = 1000;
    private static final int SAVE_REQUEST = 7301, OPEN_REQUEST = 7302;

    private Backups.Sizes sizes;
    private final List<Long> groups = new ArrayList<>();
    private Backups.Copy toSave;
    private AlertDialog progress;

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
        return "Копия и очистка";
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
        items.add(UItem.asHeader("Резервная копия"));
        if (ready) {
            long last = Backups.lastTime(currentAccount);
            items.add(UItem.asButton(NOW, "Сделать копию сейчас", Backups.isSending(currentAccount) ? "готовится…" : last == 0 ? "ещё не было" : LocaleController.formatDateAudio(last / 1000, true)));
            items.add(UItem.asCheck(AUTO, "Делать каждый день").setChecked(Backups.isAuto(currentAccount)));
            if (Backups.phoneAvailable()) {
                items.add(UItem.asButton(WHERE, "Где хранить", PLACES[Backups.where(currentAccount) - 1]));
            }
            items.add(UItem.asButton(TO_FILE, "Сохранить в другое место"));
            if (secret.isPassword()) {
                items.add(UItem.asButton(CHECK, "Проверить, помню ли пароль"));
                items.add(UItem.asButton(CHANGE, "Сменить пароль"));
            } else {
                items.add(UItem.asButton(SHOW_CODE, "Показать код"));
                items.add(UItem.asButton(CHANGE, "Перейти на пароль"));
            }
        } else {
            items.add(UItem.asButton(ENABLE, "Включить резервную копию").accent());
        }
        items.add(UItem.asShadow("В копии только тексты открытых вами сообщений и ключи к фото и файлам, поэтому она маленькая. Сами файлы хранит Telegram в зашифрованном виде. "
                + "Без вашего пароля (или кода) копию не открыть, восстановить его нельзя.\n\nНа телефоне она лежит в «Загрузки» → «Cryptogram». Перед сменой телефона перенесите на новый всю эту папку, а на случай потери держите её и на компьютере."));

        items.add(UItem.asHeader("Восстановление"));
        items.add(UItem.asButton(RESTORE, "Вернуть переписку из копии"));
        items.add(UItem.asShadow("Для нового телефона или после очистки. К тому, что уже есть, добавится недостающее."));

        items.add(UItem.asHeader("Место на телефоне"));
        groups.clear();
        if (sizes != null) {
            for (Map.Entry<Long, Long> e : sizes.groups.entrySet()) {
                TLRPC.Chat chat = e.getKey() < 0 ? MessagesController.getInstance(currentAccount).getChat(-e.getKey()) : null;
                TLRPC.User user = e.getKey() > 0 ? MessagesController.getInstance(currentAccount).getUser(e.getKey()) : null;
                String title = user != null ? org.telegram.messenger.UserObject.getUserName(user) : chat != null ? chat.title : e.getKey() > 0 ? "Личный чат" : "Группа";
                items.add(UItem.asButton(GROUP + groups.size(), title, AndroidUtilities.formatFileSize(e.getValue())));
                groups.add(e.getKey());
            }
        }
        items.add(UItem.asButton(DELETE_ALL, "Удалить все файлы", sizes == null ? "…" : AndroidUtilities.formatFileSize(sizes.total)));
        items.add(UItem.asShadow("Удаляются расшифрованные фото, видео, голосовые и файлы. Переписка остаётся, а файл снова скачается, когда вы его откроете."));
        if (ready) {
            items.add(UItem.asButton(WIPE, "Убрать с телефона и файлы, и тексты").red());
            items.add(UItem.asShadow("Сначала сделается свежая копия. Тексты удалятся, только когда она сохранена и проверена."));
        }
        items.add(UItem.asButton(TELEGRAM_CACHE, "Кеш обычных чатов Telegram"));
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
            case TO_FILE:
                saveToFile();
                break;
            case WHERE:
                chooseWhere();
                break;
            case SHOW_CODE:
                askPasscode(() -> {
                    Backup.Secret secret = Backups.secret(currentAccount);
                    showCode(secret == null ? null : secret.code, "Ваш код", "Закрыть", null);
                });
                break;
            case CHANGE:
                askPasscode(() -> newPassword("", ""));
                break;
            case CHECK:
                confirmSecret("Проверка пароля", "Введите пароль копии.", () -> message("Всё верно", "Этим паролем копия откроется.", null));
                break;
            case RESTORE:
                restore();
                break;
            case DELETE_ALL:
                deleteFiles(0, "Удалить все расшифрованные файлы?", "Во всех чатах с замком и во всех аккаунтах на этом телефоне.");
                break;
            case WIPE:
                wipe();
                break;
            case TELEGRAM_CACHE:
                presentFragment(new CacheControlActivity());
                break;
            default:
                if (item.id >= GROUP && item.id - GROUP < groups.size()) {
                    deleteFiles(groups.get(item.id - GROUP), "Удалить файлы этого чата?", TextUtils.isEmpty(item.text) ? "" : "Чат: " + item.text + ".");
                }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    // ---- the code ----

    private void enable() {
        Backup.Secret other = Backups.secretOfOtherAccount(currentAccount);
        if (other != null) {
            Backups.setSecret(currentAccount, other);
            update();
            message("Копия включена", (other.isPassword() ? "Пароль" : "Код") + " тот же, что и у вашего другого аккаунта на этом телефоне. Сейчас сделается первая копия.", this::sendNow);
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
        View view = passwordFields(fields, "Пароль", "Ещё раз");
        fields[0].setText(typedBefore);
        fields[0].setSelection(fields[0].length());
        secret(new AlertDialog.Builder(getParentActivity())
                .setTitle(change ? "Новый пароль копии" : "Придумайте пароль копии")
                .setMessage((problem.isEmpty() ? "" : problem + "\n\n") + "Не меньше 8 символов, а лучше фраза из 4–5 несвязанных слов: её легко запомнить и трудно подобрать. Не берите пароль от других сайтов.\n\n"
                        + "Если забыть пароль, копию не откроет никто." + (change ? " Прежние копии открываются прежним паролем или кодом." : ""))
                .setView(view)
                .setPositiveButton("Готово", (d, w) -> {
                    String password = fields[0].getText().toString(), again = fields[1].getText().toString();
                    hide(fields);
                    String weak = Backup.weakness(password);
                    if (weak == null && SharedConfig.passcodeHash.length() > 0 && (SharedConfig.checkPasscode(password) || Duress.matches(password))) {
                        weak = "Это код-пароль приложения. Для копии нужен другой.";
                    }
                    if (weak == null && !Backup.cleanPassword(password).equals(Backup.cleanPassword(again))) {
                        weak = "Пароли в двух полях не совпали.";
                    }
                    if (weak != null) {
                        String text = weak;
                        AndroidUtilities.runOnUIThread(() -> newPassword(text, password), 200);
                        return;
                    }
                    busy(true);
                    Backups.makePassword(password, (made, error) -> {
                        busy(false);
                        if (error != null) {
                            message("Не получилось", error, null);
                            return;
                        }
                        Backups.setSecret(currentAccount, made);
                        update();
                        sendNow();
                    });
                })
                .setNegativeButton("Отмена", (d, w) -> hide(fields))
                .setNeutralButton("Код на бумаге", (d, w) -> {
                    hide(fields);
                    AndroidUtilities.runOnUIThread(this::newCode, 200);
                }));
    }

    private void newCode() {
        String code = Backup.newCode();
        showCode(code, "Запишите код на бумаге", "Код записан", () -> checkPaper(code, "Введите код с бумаги. Без него копию не откроет никто, и вы тоже.", ""));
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
        show.setText("Показать пароль");
        show.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        show.setTextColor(Theme.getColor(Theme.key_dialogTextLink));
        show.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(10), AndroidUtilities.dp(24), AndroidUtilities.dp(10));
        boolean[] visible = new boolean[1];
        show.setOnClickListener(v -> {
            visible[0] = !visible[0];
            show.setText(visible[0] ? "Скрыть пароль" : "Показать пароль");
            for (EditTextBoldCursor field : fields) {
                field.setTransformationMethod(visible[0] ? null : android.text.method.PasswordTransformationMethod.getInstance());
                field.setSelection(field.length());
            }
        });
        layout.addView(show, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        return layout;
    }

    private void askPassword(String title, String text, Utilities.Callback<String> callback) {
        if (getParentActivity() == null) {
            return;
        }
        EditTextBoldCursor[] fields = new EditTextBoldCursor[1];
        View view = passwordFields(fields, "Пароль копии");
        secret(new AlertDialog.Builder(getParentActivity()).setTitle(title).setMessage(text).setView(view)
                .setPositiveButton("Готово", (d, w) -> {
                    hide(fields);
                    if (fields[0].length() > 0) {
                        callback.run(fields[0].getText().toString());
                    }
                })
                .setNegativeButton("Отмена", (d, w) -> hide(fields)));
    }

    /** Goes on only if the user really has the password or the paper. */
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
                    message("Код не совпал", "Ничего не изменено. Нажмите «Показать код» и сверьте его с бумагой.", null);
                }
            });
            return;
        }
        askPassword(title, text, typed -> {
            busy(true);
            Backups.checkPassword(secret, typed, (ok, error) -> {
                busy(false);
                if (error != null) {
                    message("Не получилось", error, null);
                } else if (ok) {
                    next.run();
                } else {
                    message("Пароль не подходит", "Проверьте язык клавиатуры и большие буквы. Если пароль забыт, нажмите «Сменить пароль»: пока переписка на телефоне, это не страшно.", null);
                }
            });
        });
    }

    private void checkPaper(String code, String text, String typedBefore) {
        askCode("Проверим запись", text, typedBefore, typed -> {
            if (!code.equals(typed)) {
                // only here, where the code has just been shown to the same person, it is safe to say where the mistake is
                StringBuilder wrong = new StringBuilder();
                for (int i = 0; i < code.length(); i += GROUP_DIGITS) {
                    if (!code.regionMatches(i, typed, i, GROUP_DIGITS)) {
                        wrong.append(wrong.length() == 0 ? "" : ", ").append(i / GROUP_DIGITS + 1);
                    }
                }
                AndroidUtilities.runOnUIThread(() -> checkPaper(code, "Не совпали секции: " + wrong + ". Сверьте их с бумагой. Если ошибка в самой записи, нажмите «Отмена» и начните заново с новым кодом.", typed), 200);
                return;
            }
            Backups.setSecret(currentAccount, Backup.Secret.ofCode(code));
            update();
            sendNow();
        });
    }

    private static final int GROUP_DIGITS = 5;

    /** Six numbered cells, two in a row: the same order on the paper, when the code is shown and when it is typed. */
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
                .setMessage("Запишите шесть секций вместе с номерами, слева направо. Храните бумагу дома, не в телефоне и не в переписке. Снимок этого экрана сделать нельзя.")
                .setView(grid(cells))
                .setPositiveButton(button, (d, w) -> {
                    if (next != null) {
                        next.run();
                    }
                });
        if (next != null) {
            builder.setNegativeButton("Отмена", null);
        }
        secret(builder);
    }

    /** Neither a screenshot nor the list of recent apps may show it. */
    private void secret(AlertDialog.Builder builder) {
        AlertDialog dialog = builder.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        dialog.setCanceledOnTouchOutside(false);
        showDialog(dialog);
    }

    private EditTextBoldCursor field(FrameLayout frame, int inputType, String hint) {
        return field(frame, inputType, hint, true);
    }

    private EditTextBoldCursor field(FrameLayout frame, int inputType, String hint, boolean focus) {
        EditTextBoldCursor edit = new EditTextBoldCursor(getParentActivity());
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
                // nothing left here: the last digit of the previous cell goes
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
                .setPositiveButton("Готово", (d, w) -> {
                    StringBuilder typed = new StringBuilder();
                    StringBuilder unfinished = new StringBuilder();
                    for (int i = 0; i < cells.length; i++) {
                        // spaces keep the place of every section
                        typed.append(String.format("%-" + GROUP_DIGITS + "s", cells[i].getText()));
                        if (cells[i].length() != GROUP_DIGITS) {
                            unfinished.append(unfinished.length() == 0 ? "" : ", ").append(i + 1);
                        }
                        AndroidUtilities.hideKeyboard(cells[i]);
                    }
                    String code = unfinished.length() > 0 ? null : Backup.cleanCode(typed.toString());
                    if (code == null) {
                        AndroidUtilities.runOnUIThread(() -> askCode(title, "Не дописаны секции: " + unfinished + ". В каждой должно быть 5 цифр.", typed.toString(), callback), 200);
                    } else {
                        callback.run(code);
                    }
                })
                .setNegativeButton("Отмена", (d, w) -> {
                    for (EditTextBoldCursor cell : cells) {
                        AndroidUtilities.hideKeyboard(cell);
                    }
                }));
    }

    /** Keeps five digits in a cell; what does not fit (fast typing, a pasted code) goes on to the next cells. */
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
                break; // an extra digit must not erase a section that is already filled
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

    /** Somebody who got the unlocked phone for a minute must not carry the code away. */
    private void askPasscode(Runnable next) {
        if (SharedConfig.passcodeHash.length() == 0) {
            next.run();
            return;
        }
        if (SharedConfig.passcodeRetryInMs > 0) {
            message("Слишком много попыток", "Заблокируйте приложение и войдите снова.", null);
            return;
        }
        FrameLayout frame = new FrameLayout(getParentActivity());
        EditTextBoldCursor edit = field(frame, SharedConfig.passcodeType == SharedConfig.PASSCODE_TYPE_PIN
                ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, "Код-пароль приложения");
        secret(new AlertDialog.Builder(getParentActivity()).setTitle("Код-пароль").setView(frame)
                .setPositiveButton("Готово", (d, w) -> {
                    AndroidUtilities.hideKeyboard(edit);
                    if (Duress.confirm(edit.getText().toString())) {
                        SharedConfig.badPasscodeTries = 0;
                        SharedConfig.saveConfig();
                        AndroidUtilities.runOnUIThread(next, 200);
                    } else {
                        SharedConfig.increaseBadPasscodeTries();
                        message("Неверный код-пароль", "", null);
                    }
                })
                .setNegativeButton("Отмена", (d, w) -> AndroidUtilities.hideKeyboard(edit)));
    }

    // ---- actions ----

    private void sendNow() {
        String place = place();
        Backups.save(currentAccount, false, (copy, error) -> {
            update();
            message(error == null ? "Копия готова" : "Копия не сделана", error == null ? "Сохранено сообщений: " + copy.texts.size() + ", размер "
                    + AndroidUtilities.formatFileSize(copy.size) + ". Файл лежит " + place + "." : error, null);
        });
        update();
    }

    private static final String[] PLACES = {"На телефоне", "В «Избранном»", "И там, и там"};

    private String place() {
        int where = Backups.where(currentAccount);
        return where == Backups.PHONE ? "в «Загрузки» → «Cryptogram»" : where == Backups.SAVED ? "в «Избранном»" : "в «Загрузки» → «Cryptogram» и в «Избранном»";
    }

    private void chooseWhere() {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle("Где хранить копию?")
                .setItems(PLACES, (d, which) -> {
                    Backups.setWhere(currentAccount, which + 1);
                    update();
                })
                .setNegativeButton("Отмена", null)
                .create());
    }

    private void wipe() {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle("Убрать переписку с телефона?")
                .setMessage("Из «Копии» её можно вернуть, но только с вашим паролем или кодом. Сейчас проверим, что он у вас есть.\n\n"
                        + "Старые сообщения в чатах с замком перестанут читаться на этом телефоне. Новые будут работать как обычно. У других участников ничего не изменится.")
                .setPositiveButton("Продолжить", (d, w) -> AndroidUtilities.runOnUIThread(() ->
                        confirmSecret("Проверка перед удалением", "Так мы убедимся, что вы сможете вернуть переписку.", () -> {
                            busy(true);
                            String place = place();
                            Backups.save(currentAccount, true, (copy, error) -> {
                                if (error != null) {
                                    busy(false);
                                    update();
                                    message("Не получилось", error, null);
                                    return;
                                }
                                Backups.deleteFiles(currentAccount, 0, (freed, e) -> {
                                    busy(false);
                                    closeChats();
                                    measure();
                                    message("Готово", "Убрано сообщений: " + copy.texts.size() + ", освобождено " + AndroidUtilities.formatFileSize(freed) + ". Копия лежит " + place + ". Не удаляйте её: без неё эти тексты не вернуть.", null);
                                });
                            });
                        }), 200))
                .setNegativeButton("Отмена", null)
                .create());
    }

    private void deleteFiles(long group, String title, String text) {
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(title)
                .setMessage(text + " Переписка останется. Файлы можно скачать снова, если сообщения с ними не удалены из чата.")
                .setPositiveButton("Удалить", (d, w) -> Backups.deleteFiles(currentAccount, group, (freed, error) -> {
                    closeChats();
                    measure();
                    message("Готово", "Освобождено " + AndroidUtilities.formatFileSize(freed) + ".", null);
                }))
                .setNegativeButton("Отмена", null)
                .create());
    }

    private void saveToFile() {
        busy(true);
        Backups.create(currentAccount, (copy, error) -> {
            busy(false);
            if (error != null || getParentActivity() == null) {
                message("Копия не сделана", error, null);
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
                message("Копия не сделана", "На телефоне нет приложения «Файлы».", null);
            }
        });
    }

    private void restore() {
        boolean here = Backups.hasOnPhone();
        String choose = "Выбрать файлы (новый телефон)", saved = "Из «Избранного» Telegram";
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle("Откуда вернуть?")
                .setItems(here ? new CharSequence[]{"Из копий этого телефона", choose, saved} : new CharSequence[]{choose, saved}, (d, index) -> {
                    int which = here ? index : index + 1;
                    if (which == 0) {
                        restore(Backups.phoneFiles());
                        return;
                    }
                    if (which == 2) {
                        restore(null);
                        return;
                    }
                    try {
                        AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(ApplicationLoader.applicationContext, "Отметьте все файлы cryptogram-copy", android.widget.Toast.LENGTH_LONG).show());
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        if (android.os.Build.VERSION.SDK_INT >= 26) {
                            intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                                    android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/Cryptogram"));
                        }
                        startActivityForResult(intent, OPEN_REQUEST);
                    } catch (Exception e) {
                        FileLog.e(e);
                        message("Не получилось", "На телефоне нет приложения «Файлы».", null);
                    }
                })
                .setNegativeButton("Отмена", null)
                .create());
    }

    /** What this phone knows is tried first, the password is needed only on a new one. files == null: "Saved Messages". */
    private void restore(List<Backups.Opener> files) {
        restore(files, Backups.keyring(currentAccount, null, null), false);
    }

    private void askAndRestore(List<Backups.Opener> files, boolean password, boolean wrong) {
        if (password) {
            askPassword("Пароль копии", wrong ? "Пароль не подошёл. Проверьте язык клавиатуры и большие буквы." : "Введите пароль, с которым сделана копия.",
                    typed -> restore(files, Backups.keyring(currentAccount, null, typed), true));
        } else {
            askCode("Код копии", wrong ? "Код не подошёл. Сверьте секции с бумагой." : "Эта копия закрыта кодом: введите 30 цифр с бумаги.",
                    typed -> restore(files, Backups.keyring(currentAccount, typed, null), true));
        }
    }

    private void restore(List<Backups.Opener> files, Backup.Keyring keys, boolean typed) {
        busy(true);
        Backups.Done<Backups.Restored> done = (result, error) -> {
            busy(false);
            if (error != null) {
                if (result != null && result.otherCode > 0) {
                    AndroidUtilities.runOnUIThread(() -> askAndRestore(files, result.needPassword, typed), 250);
                } else {
                    message("Не получилось", error, null);
                }
                return;
            }
            closeChats();
            measure();
            message("Переписка возвращена", "Добавлено сообщений: " + result.added + ". Копия от " + LocaleController.formatDateAudio(result.time / 1000, true) + "."
                    + (result.failed > 0 ? "\n\nНе прочитано файлов: " + result.failed + "." : "")
                    + (result.otherCode > 0 ? "\n\nЕсть и копии с другим паролем или кодом: " + result.otherCode + ". Чтобы вернуть их, нажмите «Открыть остальные»." : "")
                    + "\n\nНа новом телефоне откройте чат и нажмите замок, чтобы писать отсюда.", null, result.otherCode > 0 ? () -> askAndRestore(files, result.needPassword, false) : null);
        };
        if (files == null) {
            Backups.restoreFromSaved(currentAccount, keys, done);
        } else {
            Backups.restoreFromFiles(currentAccount, keys, files, done);
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        Uri uri = resultCode == Activity.RESULT_OK && data != null ? data.getData() : null;
        if (requestCode == OPEN_REQUEST && resultCode == Activity.RESULT_OK && data != null) {
            List<Backups.Opener> files = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    files.add(Backups.opener(data.getClipData().getItemAt(i).getUri()));
                }
            } else if (uri != null) {
                files.add(Backups.opener(uri));
            }
            if (!files.isEmpty()) {
                AndroidUtilities.runOnUIThread(() -> restore(files), 300);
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
                    message(result ? "Копия сохранена" : "Копия не сохранена", result ? "Сообщений в файле: " + copy.texts.size() + ". Открыть его можно только с вашим паролем или кодом." : "Файл записался с ошибкой. Попробуйте выбрать другую папку.", null);
                });
            });
        }
    }

    // ---- small things ----

    /** Chats that are already open keep the old state of files and texts. */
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

    private void message(String title, String text, Runnable next) {
        message(title, text, next, null);
    }

    private void message(String title, String text, Runnable next, Runnable otherCode) {
        // later, because another dialog may be closing right now
        AndroidUtilities.runOnUIThread(() -> {
            if (getParentActivity() == null || isFinished || Duress.isActive()) {
                return;
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity()).setTitle(title).setMessage(text)
                    .setPositiveButton("Хорошо", (d, w) -> {
                        if (next != null) {
                            AndroidUtilities.runOnUIThread(next, 200);
                        }
                    });
            if (otherCode != null) {
                builder.setNegativeButton("Открыть остальные", (d, w) -> AndroidUtilities.runOnUIThread(otherCode, 200));
            }
            showDialog(builder.create());
        }, 250);
    }
}
