package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class Feeds {

    static final int GENERAL = 0, MAX = 5, MAX_NAME = 20;

    private static final String LIST = "list", LAST = "last", CHOSEN = "chosen";

    private Feeds() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram", Activity.MODE_PRIVATE);
    }

    static String key(String name, int account, int feed) {
        return "feed_" + name + (feed == GENERAL ? "" : "." + feed) + "_" + UserConfig.getInstance(account).getClientUserId();
    }

    static Map<Integer, String> parse(String text) {
        final Map<Integer, String> names = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            final int at = line.indexOf('\t');
            try {
                final int id = at <= 0 ? 0 : Integer.parseInt(line.substring(0, at));
                if (id > 0 && at + 1 < line.length() && names.size() < MAX - 1) {
                    names.put(id, line.substring(at + 1));
                }
            } catch (NumberFormatException ignore) {
            }
        }
        return names;
    }

    static Map<Integer, String> own(int account) {
        return parse(prefs().getString(key(LIST, account, GENERAL), ""));
    }

    private static void save(int account, Map<Integer, String> names) {
        final StringBuilder text = new StringBuilder();
        for (Map.Entry<Integer, String> name : names.entrySet()) {
            text.append(name.getKey()).append('\t').append(name.getValue()).append('\n');
        }
        prefs().edit().putString(key(LIST, account, GENERAL), text.toString()).apply();
    }

    static boolean exists(int account, int feed) {
        return feed == GENERAL || own(account).containsKey(feed);
    }

    static String name(int account, int feed) {
        final String name = own(account).get(feed);
        return name == null ? t("feed.general") : name;
    }

    static String clean(String typed) {
        final String name = typed.replaceAll("[\\s\\p{Cc}]+", " ").trim();
        return name.length() <= MAX_NAME ? name : name.substring(0, Character.isHighSurrogate(name.charAt(MAX_NAME - 1)) ? MAX_NAME - 1 : MAX_NAME).trim();
    }

    static boolean isTaken(int account, String name, int except) {
        if (name.equalsIgnoreCase(t("feed.general"))) {
            return true;
        }
        for (Map.Entry<Integer, String> own : own(account).entrySet()) {
            if (own.getKey() != except && own.getValue().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    static int add(int account, String name) {
        final Map<Integer, String> names = own(account);
        if (name.isEmpty() || names.size() >= MAX - 1) {
            return GENERAL;
        }
        int feed;
        do {
            feed = 1 + new SecureRandom().nextInt(1 << 30);
        } while (names.containsKey(feed));
        names.put(feed, name);
        save(account, names);
        return feed;
    }

    static void rename(int account, int feed, String name) {
        final Map<Integer, String> names = own(account);
        if (!name.isEmpty() && names.containsKey(feed)) {
            names.put(feed, name);
            save(account, names);
        }
    }

    static void remove(int account, int feed) {
        final Map<Integer, String> names = own(account);
        if (names.remove(feed) == null) {
            return;
        }
        save(account, names);
        final String end = key("", account, feed).substring("feed_".length());
        final SharedPreferences.Editor editor = prefs().edit();
        for (String key : prefs().getAll().keySet()) {
            if (key.startsWith("feed_") && key.endsWith(end)) {
                editor.remove(key);
            }
        }
        editor.apply();
    }

    static int last(int account) {
        final int feed = prefs().getInt(key(LAST, account, GENERAL), GENERAL);
        return exists(account, feed) ? feed : GENERAL;
    }

    static void setLast(int account, int feed) {
        prefs().edit().putInt(key(LAST, account, GENERAL), feed).apply();
    }

    static HashSet<String> chosen(int account, int feed) {
        return new HashSet<>(prefs().getStringSet(key(CHOSEN, account, feed), Collections.emptySet()));
    }

    private static void choose(int account, int feed, String source, boolean value) {
        final HashSet<String> chosen = chosen(account, feed);
        if (exists(account, feed) && (value ? chosen.add(source) : chosen.remove(source))) {
            prefs().edit().putStringSet(key(CHOSEN, account, feed), chosen).apply();
        }
    }

    static void setChannel(int account, int feed, long dialogId, boolean value) {
        choose(account, feed, String.valueOf(dialogId), value);
    }

    static Set<Long> marks(int account, int feed) {
        if (feed == GENERAL) {
            return Bookmarks.inFeed(account);
        }
        final HashSet<String> chosen = chosen(account, feed);
        final Set<Long> marks = new HashSet<>();
        for (long dialogId : Bookmarks.all(account).keySet()) {
            if (chosen.contains(String.valueOf(dialogId)) && !Hidden.hides(account, dialogId)) {
                marks.add(dialogId);
            }
        }
        return marks;
    }

    static void setMark(int account, int feed, long dialogId, boolean value) {
        if (feed == GENERAL) {
            Bookmarks.setInFeed(account, dialogId, value);
        } else {
            setChannel(account, feed, dialogId, value);
        }
    }

    static boolean hasMark(int account, long dialogId) {
        boolean has = Bookmarks.inFeed(account).contains(dialogId);
        for (int feed : own(account).keySet()) {
            has |= chosen(account, feed).contains(String.valueOf(dialogId));
        }
        return has;
    }

    static ArrayList<Rss.Site> sites(int account, int feed) {
        if (feed == GENERAL) {
            return Rss.inFeed(account);
        }
        final HashSet<String> chosen = chosen(account, feed);
        final ArrayList<Rss.Site> sites = Rss.sites(account);
        sites.removeIf(site -> !chosen.contains(site.url));
        return sites;
    }

    static void setSite(int account, int feed, long id, boolean value) {
        if (feed == GENERAL) {
            Rss.setInFeed(account, id, value);
            return;
        }
        for (Rss.Site site : Rss.sites(account)) {
            if (site.id() == id) {
                choose(account, feed, site.url, value);
            }
        }
    }

    static void forgetSite(int account, String url) {
        for (int feed : own(account).keySet()) {
            choose(account, feed, url, false);
        }
    }

    static void forgetChannel(int account, long dialogId) {
        for (int feed : own(account).keySet()) {
            setChannel(account, feed, dialogId, false);
        }
    }

    static void forgetChat(int account, long dialogId) {
        forgetChannel(account, dialogId);
        final HashSet<String> hidden = Extras.feedHidden(account);
        if (hidden.remove(String.valueOf(dialogId))) {
            Extras.setFeedHidden(account, hidden);
        }
        final ArrayList<Integer> feeds = new ArrayList<>(own(account).keySet());
        feeds.add(GENERAL);
        for (int feed : feeds) {
            final String place = Extras.feedPlace(account, feed);
            if (place != null && place.startsWith(dialogId + ":")) {
                Extras.setFeedPlace(account, feed, null);
            }
        }
    }
}
