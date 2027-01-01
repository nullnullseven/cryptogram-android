package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;

public class Memo extends Shown {

    private static final int POLICY = 1, SERVER = 2, SYMBOLIC = 3, RYS = 4, OLD_BUG = 5, GREEN = 6, ATTACKS = 7, WHONIX = 8, POLICE = 9, BASE = 10, KEYS = 11, PEOPLE = 12;
    private static final String ANALYSIS = "https://github.com/nullnullseven/telegram-mtproto-server-analysis/blob/main/";

    private final boolean botsFirst, openFirst;

    public Memo(boolean botsFirst) {
        this(botsFirst, false);
    }

    Memo(boolean botsFirst, boolean openFirst) {
        this.botsFirst = botsFirst;
        this.openFirst = openFirst;
    }

    private void open(ArrayList<UItem> items) {
        section(items, t("memo.public"),
                t("memo.publicText", t("safety.title"), t("trail.title")));
    }

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    protected CharSequence getTitle() {
        return t("memo.title");
    }

    private void section(ArrayList<UItem> items, String title, String text) {
        final TextView view = new TextView(getContext());
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        view.setLineSpacing(dp(3), 1f);
        view.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        view.setPadding(dp(21), dp(4), dp(21), dp(16));
        view.setText(AndroidUtilities.replaceTags(text));
        items.add(UItem.asHeader(title));
        items.add(UItem.asCustom(view));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (botsFirst) {
            section(items, t("memo.bots"),
                    t("memo.botsText"));
        }
        section(items, t("memo.usual"),
                t("memo.usualText"));
        if (openFirst) {
            open(items);
        }
        section(items, t("memo.can"),
                t("memo.canText") + "\n\n**" + t("memo.deleted") + "**\n\n" + t("memo.deletedText"));
        if (!openFirst) {
            open(items);
        }
        if (!botsFirst) {
            section(items, t("memo.bots"),
                    t("memo.botsText"));
        }
        section(items, t("memo.protocol"),
                t("memo.protocolText"));
        section(items, t("memo.lock"),
                t("memo.lockText"));
        section(items, t("memo.quantum"),
                t("memo.quantumText"));
        section(items, t("memo.not"),
                t("memo.notText"));
        section(items, t("memo.place"),
                t("memo.placeText"));
        section(items, t("memo.provider"),
                t("memo.providerText"));
        section(items, t("memo.proxy"),
                t("net.leaks"));
        section(items, t("memo.helps"),
                t("memo.helpsText"));

        items.add(UItem.asHeader(t("memo.more")));
        items.add(UItem.asButton(POLICY, t("memo.policy"), t("memo.english")));
        items.add(UItem.asButton(BASE, t("memo.base"), t("memo.english")));
        items.add(UItem.asButton(KEYS, t("memo.keyDocs"), t("memo.english")));
        items.add(UItem.asButton(SERVER, t("memo.server"), russian() ? t("memo.russian") : t("memo.english")));
        items.add(UItem.asButton(GREEN, t("memo.green"), t("memo.english")));
        items.add(UItem.asButton(POLICE, t("memo.police"), t("memo.english")));
        items.add(UItem.asButton(PEOPLE, t("memo.people"), t("memo.russian")));
        items.add(UItem.asButton(ATTACKS, t("memo.attacks"), t("memo.english")));
        items.add(UItem.asButton(OLD_BUG, t("memo.oldBug"), t("memo.english")));
        items.add(UItem.asButton(SYMBOLIC, t("memo.traffic", "Symbolic"), t("memo.english")));
        items.add(UItem.asButton(RYS, t("memo.traffic", "rys.io"), t("memo.english")));
        items.add(UItem.asButton(WHONIX, t("memo.whonix"), t("memo.english")));
        items.add(UItem.asShadow(t("memo.serverNote")));
    }

    private static boolean russian() {
        return "ru".equals(LocaleController.getInstance().getCurrentLocale().getLanguage());
    }

    private static String link(int id) {
        switch (id) {
            case POLICY: return "https://telegram.org/privacy";
            case BASE: return "https://core.telegram.org/api/updates";
            case KEYS: return "https://core.telegram.org/mtproto/description";
            case SERVER: return ANALYSIS + (russian() ? "mtproto-telegram-ru.md" : "mtproto-telegram.md");
            case SYMBOLIC: return "https://symbolic.software/blog/2026-05-21-telegram-mtproto-review/";
            case OLD_BUG: return "https://words.filippo.io/telegram-ecdh/";
            case GREEN: return "https://blog.cryptographyengineering.com/2024/08/25/telegram-is-not-really-an-encrypted-messaging-app/";
            case POLICE: return "https://www.scmp.com/news/china/politics/article/3310749/chinas-next-gen-surveillance-tools-get-ai-boost-target-telegram-and-vpn-users";
            case PEOPLE: return "https://ru.themoscowtimes.com/2024/03/06/rossiiskie-siloviki-nachali-zakupat-sistemi-dlya-deanonimizatsii-polzovatelei-telegram-a123755";
            case ATTACKS: return "https://mtpsym.github.io/";
            case WHONIX: return "https://www.whonix.org/wiki/Telegram";
            case RYS: return "https://rys.io/en/179.html";
            default: return null;
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        final String link = link(item.id);
        if (link != null) {
            Links.allow(link);
            Browser.openUrl(getContext(), link);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
