package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.InputMethodManager;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;

public class Keys extends Shown {

    private static final int CHANGE = 1, LIST = 2, NOW = 3, CASE = 10, GOOD = 20;
    static final String[][] CASES = {
            {"2017, ai.type", "keys.aitype", "https://thenextweb.com/news/personal-info-31-million-people-leaked-popular-virtual-keyboard-ai-type"},
            {"2016, SwiftKey", "keys.swiftkey", "https://thenextweb.com/news/swiftkey-sharing-users-phone-numbers-email-addresses-strangers"},
            {"2022, Gboard", "keys.gboard", "https://arxiv.org/abs/2210.16947"},
            {"2024, Citizen Lab", "keys.lab", "https://citizenlab.ca/2024/04/vulnerabilities-across-keyboard-apps-reveal-keystrokes-to-network-eavesdroppers/"},
    };
    static final String[][] KEYBOARDS = {
            {"HeliBoard", "helium314.keyboard"},
            {"FlorisBoard", "dev.patrickgold.florisboard"},
            {"AnySoftKeyboard", "com.menny.android.anysoftkeyboard"},
            {"Simple Keyboard", "rkr.simplekeyboard.inputmethod"},
    };

    static String current() {
        try {
            final String id = Settings.Secure.getString(ApplicationLoader.applicationContext.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            final ComponentName name = id == null ? null : ComponentName.unflattenFromString(id);
            return name == null ? null : name.getPackageName();
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    static int online(String keyboard) {
        final String name = name(keyboard);
        return name == null ? Safety.UNKNOWN : ApplicationLoader.applicationContext.getPackageManager().checkPermission(Manifest.permission.INTERNET, keyboard)
                == PackageManager.PERMISSION_GRANTED ? Safety.WARNING : Safety.GOOD;
    }

    private static String name(String keyboard) {
        if (keyboard == null) {
            return null;
        }
        try {
            final PackageManager packages = ApplicationLoader.applicationContext.getPackageManager();
            return packages.getApplicationInfo(keyboard, 0).loadLabel(packages).toString();
        } catch (Throwable e) {
            return null;
        }
    }

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        final View view = super.createView(context);
        listView.setSections();
        view.getViewTreeObserver().addOnWindowFocusChangeListener(focused -> update());
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        update();
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected CharSequence getTitle() {
        return t("keys.title");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final String now = current(), name = name(now);
        final int state = online(now);
        items.add(UItem.asHeader(t("keys.now")));
        items.add(UItem.asButton(NOW, (state == Safety.GOOD ? "✅ " : state == Safety.WARNING ? "⚠️ " : "❔ ") + (name == null ? t("safety.unknown") : name),
                state == Safety.GOOD ? t("keys.offline") : state == Safety.WARNING ? t("keys.online") : ""));
        items.add(UItem.asShadow(t(state == Safety.GOOD ? "keys.offlineNote" : state == Safety.WARNING ? "keys.onlineNote" : "keys.unknownNote")));
        items.add(UItem.asHeader(t("keys.good")));
        for (int i = 0; i < KEYBOARDS.length; i++) {
            items.add(UItem.asButton(GOOD + i, KEYBOARDS[i][0], "F-Droid"));
        }
        items.add(UItem.asShadow(t("keys.goodNote")));
        items.add(UItem.asButton(LIST, t("keys.list")).accent());
        items.add(UItem.asButton(CHANGE, t("keys.change")).accent());
        items.add(UItem.asShadow(t("keys.listNote")));
        items.add(UItem.asHeader(t("keys.cases")));
        for (int i = 0; i < CASES.length; i++) {
            items.add(UItem.asButton(CASE + i, R.drawable.msg_report, CASES[i][0]));
            items.add(UItem.asShadow(t(CASES[i][1])));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == CHANGE || item.id == NOW) {
            final InputMethodManager methods = (InputMethodManager) getParentActivity().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (methods != null) {
                methods.showInputMethodPicker();
            }
        } else if (item.id == LIST) {
            try {
                getParentActivity().startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
            } catch (Exception e) {
                FileLog.e(e);
            }
        } else if (item.id >= GOOD && item.id < GOOD + KEYBOARDS.length) {
            Browser.openUrl(getParentActivity(), "https://f-droid.org/packages/" + KEYBOARDS[item.id - GOOD][1] + "/");
        } else if (item.id >= CASE && item.id < CASE + CASES.length) {
            Browser.openUrl(getParentActivity(), CASES[item.id - CASE][2]);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
