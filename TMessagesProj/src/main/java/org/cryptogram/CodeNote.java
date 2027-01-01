package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;

public final class CodeNote extends LinearLayout {
    private static final int OPEN = 0, SEALED = 1, LOCKED = 2;
    private final TextView title, text;

    public CodeNote(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setPadding(dp(21), dp(14), dp(21), dp(12));
        title = line(context, 16);
        title.setTypeface(AndroidUtilities.bold());
        text = line(context, 15);
        ThemeBind.textColor(text, Theme.key_windowBackgroundWhiteBlackText);
        addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
    }

    private TextView line(Context context, int size) {
        final TextView view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
        view.setLineSpacing(dp(2), 1f);
        view.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        return view;
    }

    public static boolean shown() {
        return !Duress.isActive();
    }

    private static int state() {
        if (!Vault.on() || !Vault.hasKey() || Vault.problem() != Vault.FINE) {
            return OPEN;
        }
        return Box.active() && Box.hasPassword() && !Box.failed() ? LOCKED : SEALED;
    }

    public void update() {
        final int state = state();
        title.setText(state == LOCKED ? "✅ " + t("cover.safe") : (state == SEALED ? "ℹ️ " : "⚠️ ") + t("cover.title"));
        ThemeBind.textColor(title, state == LOCKED ? Theme.key_windowBackgroundWhiteGreenText : state == SEALED ? Theme.key_windowBackgroundWhiteBlueText : Theme.key_color_orange);
        text.setText(state == LOCKED ? t("cover.locked") : state == OPEN ? t("cover.open") : Box.supported() ? t("cover.sealed") + "\n\n" + t("cover.advice") : t("cover.sealed"));
    }

    public static void link(TextSettingsCell cell) {
        final int state = state();
        final String name = t("vault.title"), value = t(state == LOCKED ? "safety.on" : state == SEALED ? "cover.none" : "safety.off");
        if (cell.getTextView().getPaint().measureText(name + value) + dp(90) < AndroidUtilities.displaySize.x) {
            cell.setTextAndValue(name, value, false);
        } else {
            cell.setText(name, false);
        }
        cell.setTag(Theme.key_windowBackgroundWhiteBlueText);
        ThemeBind.textColor(cell.getTextView(), Theme.key_windowBackgroundWhiteBlueText);
    }
}
