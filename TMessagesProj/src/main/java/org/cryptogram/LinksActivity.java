package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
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
        return t("open.title");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asRadio(PHONE, t("open.phone")).setChecked(!Extras.linksInside()));
        items.add(UItem.asRadio(INSIDE, t("open.inside")).setChecked(Extras.linksInside()));
        items.add(UItem.asShadow(t(Extras.linksInside() ? "open.insideNote" : "open.phoneNote")));
        items.add(UItem.asHeader(t("open.browsers")));
        for (int i = 0; i < BROWSERS.length; i++) {
            items.add(UItem.asButton(BROWSER + i, R.drawable.msg2_language, BROWSERS[i][0]));
            items.add(UItem.asShadow(t(BROWSERS[i][1])));
        }
        items.add(UItem.asShadow(t("open.browsersNote")));
        items.add(UItem.asHeader(t("open.avoid")));
        for (int i = 0; i < AVOID.length; i++) {
            items.add(UItem.asButton(AVOIDED + i, R.drawable.msg_report, AVOID[i][0]).red());
            items.add(UItem.asShadow(t(AVOID[i][1])));
        }
        items.add(UItem.asShadow(t("open.avoidNote")));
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
