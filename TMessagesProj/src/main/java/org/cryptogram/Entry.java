package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class Entry extends Activity {

    private static final int ACCENT = 0xff2a86c8, SECRET = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
            SHOWN = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;

    private static boolean busy;
    private static Entry current;

    private LinearLayout page;
    private EditText field;
    private Button button;
    private TextView error;
    private boolean gone, resumed;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(null);
        current = this;
        if (!Gate.isClosed()) {
            return;
        }
        final boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        final int back = dark ? 0xff17212b : 0xffffffff, ink = dark ? 0xffffffff : 0xff000000;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        getWindow().getDecorView().setBackgroundColor(back);
        getWindow().getDecorView().setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        getWindow().setStatusBarColor(back);
        getWindow().setNavigationBarColor(back);

        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(24), dp(48), dp(24), dp(24));
        page.setFilterTouchesWhenObscured(true);
        text(t("box.enterTitle"), 26, ink).setTypeface(null, android.graphics.Typeface.BOLD);
        final boolean asks = Box.hasPassword();
        text(t(asks ? "box.enterText" : "box.silent"), 18, ink);
        if (asks) {
            field = new EditText(this);
            field.setInputType(SECRET);
            field.setHint(t("box.password"));
            field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            field.setTextColor(ink);
            field.setHintTextColor(0xff8a9199);
            field.setBackgroundTintList(ColorStateList.valueOf(ACCENT));
            field.setSaveEnabled(false);
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.setLongClickable(false);
            field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            field.setOnEditorActionListener((view, action, event) -> {
                open();
                return true;
            });
            add(field, 20);
            final CheckBox show = new CheckBox(this);
            show.setText(t("box.show"));
            show.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            show.setTextColor(ink);
            show.setButtonTintList(ColorStateList.valueOf(ACCENT));
            show.setOnCheckedChangeListener((view, checked) -> {
                field.setInputType(checked ? SHOWN : SECRET);
                field.setSelection(field.length());
            });
            add(show, 8);
        }
        error = text("", 18, dark ? 0xffff7b72 : 0xffc62828);
        error.setVisibility(View.GONE);
        button = new Button(this);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        button.setTextColor(0xffffffff);
        button.setBackgroundTintList(ColorStateList.valueOf(ACCENT));
        button.setMinHeight(dp(56));
        button.setOnClickListener(view -> open());
        add(button, 16);
        if (asks && Box.isFresh()) {
            final Button cancel = new Button(this, null, android.R.attr.borderlessButtonStyle);
            cancel.setAllCaps(false);
            cancel.setText(t("box.cancel"));
            cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            cancel.setTextColor(ACCENT);
            cancel.setOnClickListener(view -> {
                if (!busy) {
                    Gate.cancel();
                    goOn();
                }
            });
            add(cancel, 8);
        }
        text(t(asks ? "box.forgot" : "box.lostNote"), 15, 0xff8a9199);
        final ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(back);
        scroll.addView(page);
        setContentView(scroll);
        if (field != null) {
            field.requestFocus();
        }
        update();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void add(View view, int top) {
        final LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(top);
        page.addView(view, params);
    }

    private TextView text(String text, int size, int color) {
        final TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setTextColor(color);
        view.setGravity(Gravity.START);
        view.setLineSpacing(0, 1.15f);
        add(view, 16);
        return view;
    }

    private void update() {
        button.setEnabled(!busy);
        button.setText(t(busy ? "box.opening" : Box.hasPassword() ? "box.open" : "box.again"));
        if (field != null) {
            field.setEnabled(!busy);
        }
    }

    private void open() {
        final String typed = field == null ? null : field.getText().toString();
        if (busy || typed != null && typed.isEmpty()) {
            return;
        }
        busy = true;
        error.setVisibility(View.GONE);
        update();
        Gate.open(typed, state -> {
            busy = false;
            if (current != null) {
                current.show(state);
            }
        });
    }

    private void show(int state) {
        if (state == Box.OPEN) {
            goOn();
            return;
        }
        if (button == null) {
            return;
        }
        update();
        error.setText(t(state == Box.WRONG ? "box.wrong" : state == Box.NO_MEMORY ? "box.noMemory" : state == Box.LOST ? "box.lost" : "box.silent"));
        error.setVisibility(View.VISIBLE);
        if (field != null) {
            field.setText("");
            field.requestFocus();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        current = this;
        resumed = true;
        if (Gate.isClosed() && button != null) {
            update();
        }
        goOn();
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (current == this) {
            current = null;
        }
        super.onDestroy();
    }

    private void goOn() {
        if (Gate.isClosed() || !resumed || gone || isFinishing()) {
            return;
        }
        gone = true;
        final Intent next = new Intent(getIntent()).setComponent(getComponentName());
        finish();
        startActivity(next);
        overridePendingTransition(0, 0);
    }
}
