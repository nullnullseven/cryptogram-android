package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

public class LinksActivity extends UniversalFragment {

    private static final int PHONE = 1, INSIDE = 2, BROWSER = 10, AVOIDED = 30;
    static final String[][] BROWSERS = {
            {"Tor Browser", "open.tor", "https://www.torproject.org/download/"},
            {"IronFox", "open.iron", "https://ironfoxoss.org/download/"},
            {"Brave", "open.brave", "https://brave.com/android/"},
            {"Firefox Focus", "open.focus", "https://www.firefox.com/mobile/focus/"},
            {"DuckDuckGo", "open.duck", "https://duckduckgo.com/app"},
    };
    static final String[][] AVOID = {
            {"Yandex Browser", "open.yandex", "https://rks.global/en/research/vpn-detection/"},
            {"Atom", "open.atom", "https://bugzilla.mozilla.org/show_bug.cgi?id=1758773"},
            {"UC Browser", "open.uc", "https://www.laptopmag.com/news/psa-this-popular-mobile-web-browser-was-harvesting-users-incognito-browsing-data-what-to-do"},
            {"Mi Browser", "open.mi", "https://thenextweb.com/news/xiaomi-is-collecting-browser-data-even-in-incognito-mode-researchers-say"},
            {"QQ Browser", "open.qq", "https://citizenlab.ca/2016/03/privacy-security-issues-qq-browser/"},
    };

    private TextView good, bad;

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        good = title(context, t("open.browsers"), Theme.key_windowBackgroundWhiteGreenText);
        bad = title(context, t("open.avoid"), Theme.key_text_RedRegular);
        final View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    protected CharSequence getTitle() {
        return t("open.title");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asRadio(PHONE, t("open.phone")).setChecked(!Extras.linksInside()));
        items.add(UItem.asRadio(INSIDE, t("open.inside")).setChecked(Extras.linksInside()));
        items.add(UItem.asShadow(t(Extras.linksInside() ? "open.insideNote" : "open.phoneNote")));
        items.add(UItem.asCustomShadow(good));
        for (int i = 0; i < BROWSERS.length; i++) {
            items.add(UItem.asButton(BROWSER + i, R.drawable.msg2_language, BROWSERS[i][0]));
            items.add(UItem.asShadow(t(BROWSERS[i][1])));
        }
        items.add(UItem.asShadow(t("open.browsersNote")));
        items.add(UItem.asCustomShadow(bad));
        for (int i = 0; i < AVOID.length; i++) {
            items.add(UItem.asButton(AVOIDED + i, R.drawable.msg_report, AVOID[i][0]).red());
            items.add(UItem.asShadow(t(AVOID[i][1])));
        }
        items.add(UItem.asShadow(t("open.avoidNote")));
    }

    private TextView title(Context context, String text, int color) {
        final TextView view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        view.setTypeface(AndroidUtilities.bold());
        view.setTextColor(getThemedColor(color));
        view.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        view.setPadding(dp(21), dp(14), dp(21), dp(10));
        view.setText(text);
        return view;
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == PHONE || item.id == INSIDE) {
            Extras.setLinksInside(item.id == INSIDE);
            listView.adapter.update(true);
        } else if (item.id >= BROWSER && item.id < BROWSER + BROWSERS.length) {
            Browser.openUrl(getParentActivity(), BROWSERS[item.id - BROWSER][2]);
        } else if (item.id >= AVOIDED && item.id < AVOIDED + AVOID.length) {
            Browser.openUrl(getParentActivity(), item.id == AVOIDED ? t("open.rks") : AVOID[item.id - AVOIDED][2]);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
