package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.text.Html;
import android.text.InputType;
import android.util.Xml;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Rss {

    static final int MAX_SITES = 50;
    private static final int MAX_BYTES = 3 * 1024 * 1024, MAX_ITEMS = 200, MAX_HTML = 20_000, MAX_TEXT = 8000, MAX_TITLE = 300, MAX_TAGS = 50;
    private static final int MAX_TIME = 18_000;
    static int maxTime = MAX_TIME;
    private static final int AHEAD = 24 * 60 * 60;

    private Rss() {}

    static final class Site {
        final String url, title;
        final boolean inFeed;

        Site(String url, boolean inFeed, String title) {
            this.url = url;
            this.inFeed = inFeed;
            this.title = title;
        }

        long id() {
            return 1L << 40 | url.hashCode() & 0xffffffffL;
        }
    }

    static final class Item {
        Site site;
        int id, date;
        long edited;
        String title = "", text = "", link;
        final ArrayList<String> pictures = new ArrayList<>();
        final ArrayList<String> tags = new ArrayList<>();
        boolean adult;

        void addTag(String tag) {
            if (tag != null && !tag.isEmpty() && tags.size() < MAX_TAGS) {
                tags.add(tag.substring(0, Math.min(tag.length(), 100)));
            }
        }

        void addPicture(String url) {
            final String address = Pictures.address(url);
            if (address != null && pictures.size() < Pictures.MAX_EACH && !pictures.contains(address)) {
                pictures.add(address);
            }
        }

        String all() {
            return title.isEmpty() || text.startsWith(title) ? text : text.isEmpty() ? title : title + "\n\n" + text;
        }
    }

    static final class Channel {
        String title = "";
        final ArrayList<Item> items = new ArrayList<>();
        int undated;
        boolean partial;
    }

    static ArrayList<Site> parseSites(String text) {
        final ArrayList<Site> sites = new ArrayList<>();
        for (String line : text.split("\n")) {
            final String[] parts = line.split("\t", 3);
            if (parts.length == 3 && parts[1].startsWith("https://")) {
                sites.add(new Site(parts[1], parts[0].equals("1"), parts[2]));
            }
        }
        return sites;
    }

    static String writeSites(List<Site> sites) {
        final StringBuilder text = new StringBuilder();
        for (Site site : sites) {
            text.append(site.inFeed ? 1 : 0).append('\t').append(site.url).append('\t').append(site.title.replaceAll("\\s+", " ")).append('\n');
        }
        return text.toString();
    }

    static ArrayList<Site> sites(int account) {
        return parseSites(Extras.sites(account));
    }

    static ArrayList<Site> inFeed(int account) {
        final ArrayList<Site> sites = sites(account);
        sites.removeIf(site -> !site.inFeed);
        return sites;
    }

    static void put(int account, String url, Site now) {
        final ArrayList<Site> sites = sites(account);
        int at = 0;
        while (at < sites.size() && !sites.get(at).url.equals(url)) {
            at++;
        }
        if (at < sites.size()) {
            sites.remove(at);
        }
        if (now != null) {
            sites.add(at, now);
        }
        Extras.setSites(account, writeSites(sites));
    }

    static void setInFeed(int account, long id, boolean value) {
        for (Site site : sites(account)) {
            if (site.id() == id) {
                put(account, site.url, new Site(site.url, value, site.title));
            }
        }
    }

    static String address(String typed) {
        if (Nostr.hasSecret(typed)) {
            return null;
        }
        if (Nostr.isNpub(typed)) {
            return Nostr.address(typed);
        }
        String text = typed.trim();
        final Matcher handle = HANDLE.matcher(text);
        if (handle.matches()) {
            text = handle.group(2) + "/@" + handle.group(1);
        }
        final String lower = text.toLowerCase(Locale.US);
        for (String scheme : new String[]{"https://", "http://", "feed://", "feed:https://", "feed:http://"}) {
            if (lower.startsWith(scheme)) {
                text = text.substring(scheme.length());
                break;
            }
        }
        try {
            final URL url = new URL("https://" + text);
            final boolean good = !text.contains("://") || text.indexOf("://") > text.indexOf('/');
            if (!good || url.getHost().indexOf('.') <= 0 || url.getUserInfo() != null || text.matches("(?s).*[\\s\\p{Cntrl}].*")) {
                return null;
            }
            final Matcher away = AWAY.matcher(url.getPath());
            if (away.matches()) {
                return new URL("https", away.group(2), "/@" + away.group(1)).toString();
            }
            return new URL("https", java.net.IDN.toASCII(url.getHost()), url.getPort(), url.getFile()).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static final Pattern HANDLE = Pattern.compile("@([\\w.-]{1,100})@([\\w-]+(?:\\.[\\w-]+)+)");
    private static final Pattern AWAY = Pattern.compile("/" + HANDLE.pattern() + "/?");
    private static final Pattern PROJECT = Pattern.compile("(https://(?:www\\.)?github\\.com/[\\w-]+/[\\w.-]+?)(?:\\.git)?/?");

    static boolean isOn(String address, String site) {
        try {
            final String host = new URL(address).getHost().toLowerCase(Locale.US);
            return host.equals(site) || host.endsWith("." + site);
        } catch (Exception e) {
            return false;
        }
    }

    static Timer limit(HttpURLConnection connection, long time) {
        final Timer timer = new Timer(true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                connection.disconnect();
            }
        }, time);
        return timer;
    }

    static byte[] load(String address) throws IOException {
        return Web.load(address, "application/rss+xml, application/atom+xml, application/xml, text/xml, */*;q=0.5", false, MAX_BYTES, maxTime);
    }

    interface Answer {
        void run(Site site, Channel channel, String error);
    }

    static void loadAll(List<Site> all, int since, Answer answer) {
        final ArrayList<Site> sites = new ArrayList<>(all), nostr = new ArrayList<>(all);
        sites.removeIf(site -> Nostr.keyOf(site.url) != null);
        nostr.removeIf(site -> Nostr.keyOf(site.url) == null);
        Nostr.loadAll(nostr, since, answer);
        if (sites.isEmpty()) {
            return;
        }
        final ExecutorService threads = Executors.newFixedThreadPool(Math.min(3, sites.size()));
        for (Site site : sites) {
            threads.execute(() -> {
                Channel channel = null;
                String error = null;
                try {
                    final int now = (int) (System.currentTimeMillis() / 1000);
                    final String actor = Bluesky.actorOf(site.url);
                    channel = actor != null ? Bluesky.load(actor, now) : parse(load(site.url), now);
                } catch (Throwable e) {
                    error = reason(e);
                }
                final Channel result = channel;
                final String why = error;
                AndroidUtilities.runOnUIThread(() -> answer.run(site, result, why));
            });
        }
        threads.shutdown();
    }

    static String reason(Throwable e) {
        final String text = e.getMessage();
        return e instanceof Nostr.Unknown ? text
                : e instanceof NoFeed ? t("rss.noFeed")
                : e instanceof java.net.SocketTimeoutException ? t("feed.noAnswer")
                : text != null && text.startsWith("HTTP ") ? text
                : e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException ? t("rss.noSite")
                : e instanceof javax.net.ssl.SSLException ? t("rss.unsafe")
                : e instanceof java.net.SocketException || e instanceof java.io.EOFException ? t("rss.broken")
                : t("feed.badAnswer");
    }

    private static void find(String address, Answer answer) {
        final Thread thread = new Thread(() -> {
            Site site = null;
            Channel channel = null;
            String error = null;
            try {
                if (Nostr.keyOf(address) != null) {
                    final Site account = Nostr.find(address);
                    AndroidUtilities.runOnUIThread(() -> answer.run(account, null, null));
                    return;
                }
                String url = address;
                byte[] data = load(url);
                final String page = new String(data, StandardCharsets.UTF_8);
                if (isPage(page)) {
                    url = linkOf(page, address);
                    if (url == null) {
                        throw new NoFeed();
                    }
                    try {
                        data = load(url);
                    } catch (IOException e) {
                        if (!String.valueOf(e.getMessage()).startsWith("HTTP 5")) {
                            throw e;
                        }
                        final Site later = new Site(url, true, titleOf(page, url));
                        AndroidUtilities.runOnUIThread(() -> answer.run(later, null, null));
                        return;
                    }
                }
                channel = parse(data, (int) (System.currentTimeMillis() / 1000));
                if (channel.items.isEmpty() && channel.undated > 0) {
                    error = t("rss.noDates");
                }
                final String title = channel.title.isEmpty() ? new URL(url).getHost() : channel.title;
                site = new Site(url, true, title);
            } catch (Throwable e) {
                error = reason(e);
            }
            final Site found = site;
            final Channel result = channel;
            final String why = error;
            AndroidUtilities.runOnUIThread(() -> answer.run(found, result, why));
        });
        thread.start();
    }

    private static final Pattern LINK = Pattern.compile("<link\\s[^<>]{1,1000}>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HREF = Pattern.compile("\\shref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);

    private static final class NoFeed extends IOException {}

    private static final Pattern TITLE = Pattern.compile("<title[^<>]{0,200}>([^<]{1,1000})</title>", Pattern.CASE_INSENSITIVE);

    static boolean isPage(String page) {
        final String start = page.substring(0, Math.min(page.length(), 2000)).toLowerCase(Locale.US);
        return (start.contains("<html") || start.contains("<!doctype html")) && !start.contains("<rss") && !start.contains("<feed") && !start.contains("<rdf:rdf");
    }

    static String titleOf(String page, String address) throws IOException {
        final Matcher title = TITLE.matcher(page);
        final String text = title.find() ? plain(title.group(1), MAX_TITLE).replaceAll("\\s+", " ") : "";
        return text.isEmpty() ? new URL(address).getHost() : text;
    }

    static String linkOf(String page, String address) {
        final Matcher project = PROJECT.matcher(address);
        return project.matches() ? project.group(1) + "/releases.atom" : feedOf(page, address);
    }

    static String feedOf(String page, String address) {
        if (!isPage(page)) {
            return null;
        }
        for (Matcher links = LINK.matcher(page); links.find(); ) {
            final String tag = links.group(), lower = tag.toLowerCase(Locale.US);
            final Matcher href = HREF.matcher(tag);
            if (lower.contains("alternate") && (lower.contains("application/rss+xml") || lower.contains("application/atom+xml")) && href.find()) {
                final String link = href.group(1) != null ? href.group(1) : href.group(2) != null ? href.group(2) : href.group(3);
                try {
                    return address(new URL(new URL(address), link.trim().replace("&amp;", "&")).toString());
                } catch (Exception e) {
                }
            }
        }
        return null;
    }

    static Channel parse(byte[] data, int now) throws Exception {
        if (new String(data, StandardCharsets.ISO_8859_1).replace("\0", "").contains("<!ENTITY")) {
            throw new IOException("entities");
        }
        final XmlPullParser xml = Xml.newPullParser();
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        try {
            xml.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true);
        } catch (Exception e) {
            FileLog.e(e);
        }
        final long end = System.nanoTime() + maxTime * 1_000_000L;
        xml.setInput(new ByteArrayInputStream(data) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                if (System.nanoTime() > end) {
                    throw new IllegalStateException("too long");
                }
                return super.read(b, off, Math.min(len, 8192));
            }
        }, null);
        final Channel channel = new Channel();
        final HashSet<Integer> ids = new HashSet<>();
        boolean known = false;
        Item item = null;
        String key = null, date = null, attached = null;
        int media = 0;
        boolean added = false;
        for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
            final String name = xml.getName();
            if (event == XmlPullParser.END_TAG && item != null && (name.equals("item") || name.equals("entry"))) {
                if (item.pictures.isEmpty()) {
                    item.addPicture(attached);
                }
                item.date = date(date);
                if (item.date == 0) {
                    channel.undated++;
                } else if (item.date <= now + AHEAD) {
                    item.date = Math.min(item.date, now);
                    item.id = (key != null ? key : item.link != null ? item.link : item.title).hashCode();
                    if ((!item.all().isEmpty() || !item.pictures.isEmpty()) && ids.add(item.id)) {
                        channel.items.add(item);
                    }
                }
                item = null;
                if (channel.items.size() >= MAX_ITEMS) {
                    break;
                }
            }
            if (event != XmlPullParser.START_TAG) {
                continue;
            }
            checkDepth(xml);
            if (!known) {
                known = name.equals("rss") || name.equals("feed") || name.equals("rdf:RDF");
                if (!known) {
                    throw new IOException("not a feed");
                }
            } else if (name.equals("item") || name.equals("entry")) {
                item = new Item();
                key = date = attached = null;
                media = 0;
            } else if (item == null) {
                if (name.equals("title") && channel.title.isEmpty()) {
                    channel.title = plain(inside(xml), MAX_TITLE).replaceAll("\\s+", " ");
                } else if (name.equals("image") || name.equals("textInput")) {
                    inside(xml);
                }
            } else {
                switch (name) {
                    case "title":
                        item.title = plain(inside(xml), MAX_TITLE).replaceAll("\\s+", " ");
                        break;
                    case "description": case "summary": case "content": case "content:encoded":
                        final String text = plain(inside(xml), MAX_TEXT);
                        if (text.length() > item.text.length()) {
                            item.text = text;
                        }
                        break;
                    case "link":
                        final String rel = xml.getAttributeValue(null, "rel"), href = xml.getAttributeValue(null, "href");
                        final String link = href != null ? href : inside(xml);
                        if (item.link == null && (rel == null || rel.equals("alternate")) && link.trim().matches("(?i)https?://[^\\s\\p{Cntrl}\\p{Cf}]{1,2000}")) {
                            item.link = link.trim();
                        }
                        break;
                    case "guid": case "id":
                        key = inside(xml).trim();
                        break;
                    case "pubDate": case "published": case "dc:date":
                        date = inside(xml);
                        break;
                    case "updated":
                        final String updated = inside(xml);
                        date = date == null ? updated : date;
                        break;
                    case "source":
                        inside(xml);
                        break;
                    case "media:content":
                        final String type = String.valueOf(xml.getAttributeValue(null, "type"));
                        final int before = item.pictures.size();
                        if (type.startsWith("image/") || type.equals("null") && "image".equals(xml.getAttributeValue(null, "medium"))) {
                            item.addPicture(xml.getAttributeValue(null, "url"));
                        }
                        media = xml.getDepth();
                        added = item.pictures.size() > before;
                        break;
                    case "media:thumbnail":
                        final String small = Pictures.address(xml.getAttributeValue(null, "url"));
                        if (media > 0 && xml.getDepth() == media + 1 && added && small != null) {
                            item.pictures.remove(item.pictures.size() - 1);
                            added = false;
                        }
                        item.addPicture(small);
                        break;
                    case "category":
                        final String term = xml.getAttributeValue(null, "term");
                        item.addTag(term != null ? term : inside(xml).trim());
                        break;
                    case "media:rating":
                        item.adult |= inside(xml).trim().equals("adult");
                        break;
                    case "enclosure":
                        if (attached == null && String.valueOf(xml.getAttributeValue(null, "type")).startsWith("image/")) {
                            attached = xml.getAttributeValue(null, "url");
                        }
                        break;
                }
            }
        }
        if (!known) {
            throw new IOException("empty");
        }
        return channel;
    }

    private static void checkDepth(XmlPullParser xml) throws IOException {
        if (xml.getDepth() > 200) {
            throw new IOException("too deep");
        }
    }

    private static String inside(XmlPullParser xml) throws Exception {
        final StringBuilder text = new StringBuilder();
        for (int depth = 1; depth > 0; ) {
            final int event = xml.next();
            if (event == XmlPullParser.END_DOCUMENT) {
                break;
            } else if (event == XmlPullParser.START_TAG) {
                checkDepth(xml);
                depth++;
            } else if (event == XmlPullParser.END_TAG) {
                depth--;
                text.append(' ');
            } else if (event == XmlPullParser.TEXT && text.length() < MAX_HTML) {
                final String part = xml.getText();
                text.append(part, 0, Math.min(part.length(), MAX_HTML - text.length()));
            }
        }
        return text.toString();
    }

    static String plain(String html, int max) {
        String text = html;
        if (text.indexOf('<') >= 0 || text.indexOf('&') >= 0) {
            text = text.replaceAll("(?is)<(script|style)\\b.*?(</\\1\\s*>|$)", " ");
            text = Html.fromHtml(text).toString();
        }
        return clean(text, max);
    }

    static String clean(String text, int max) {
        text = text.replace("\uFFFC", "").replaceAll("[\u2028\u2029]", "\n").replace('\u00A0', ' ').replaceAll("[\\p{Cntrl}&&[^\\n]]", " ").replaceAll(" {2,}", " ")
                .replaceAll("[\\u00AD\\u061C\\u200B\\u2060-\\u2065\\uFEFF\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "").replaceAll("(\\p{M}{4})\\p{M}+", "$1")
                .replaceAll(" ?\\n ?", "\n").replaceAll("\\n{3,}", "\n\n").trim();
        if (text.length() > max) {
            text = text.substring(0, Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max) + "…";
        }
        return text;
    }

    private static final String[] DATES = {"d MMM yy HH:mm:ss Z", "d MMM yy HH:mm Z", "d MMM yy HH:mm:ss", "yy-MM-dd'T'HH:mm:ssZ", "yy-MM-dd'T'HH:mmZ",
            "yy-MM-dd'T'HH:mm:ss", "yy-MM-dd HH:mm:ss", "yy-MM-dd"};

    static int date(String text) {
        if (text == null || text.trim().length() > 60) {
            return 0;
        }
        final String value = text.trim().replaceFirst("^\\p{L}+\\.?,?\\s+", "")
                .replaceFirst("(:\\d\\d)[.,]\\d+", "$1").replaceFirst("\\s*(Z|UTC?|GMT)$", text.contains("T") && text.indexOf('-') > 0 ? "+0000" : " +0000")
                .replaceFirst("([+-]\\d\\d):(\\d\\d)$", "$1$2").replaceAll("\\s+", " ");
        for (String pattern : DATES) {
            final SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            format.setLenient(false);
            try {
                final long seconds = format.parse(value).getTime() / 1000;
                return seconds > 0 && seconds < Integer.MAX_VALUE ? (int) seconds : 0;
            } catch (ParseException e) {
            }
        }
        return 0;
    }

    public static class Screen extends UniversalFragment {

        private static final int ADD = 1, PICTURES = 2, FIRST = 100;
        private final int feed;
        private ArrayList<Site> sites = new ArrayList<>();
        private boolean busy;

        Screen(int feed) {
            this.feed = feed;
        }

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
            return t("rss.title") + (feed == Feeds.GENERAL ? "" : ": " + Feeds.name(currentAccount, feed));
        }

        @Override
        protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            sites = sites(currentAccount);
            items.add(UItem.asButton(ADD, R.drawable.msg_link, busy ? t("feed.loading") : t("rss.add")).accent());
            items.add(UItem.asShadow(t("rss.kinds")));
            items.add(UItem.asCheck(PICTURES, t("pic.always")).setChecked(Extras.feedPictures(currentAccount)));
            items.add(UItem.asShadow(t("pic.note") + "\n\n" + t("rss.note") + "\n\n" + t("rss.nostr")));
            final java.util.HashSet<String> chosen = Feeds.chosen(currentAccount, feed);
            for (int i = 0; i < sites.size(); i++) {
                final Site site = sites.get(i);
                items.add(UItem.asCheck(FIRST + i, site.title).setChecked(feed == Feeds.GENERAL ? site.inFeed : chosen.contains(site.url)));
            }
            if (!sites.isEmpty()) {
                items.add(UItem.asShadow(t("rss.use")));
            }
        }

        private void update() {
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        }

        @Override
        protected void onClick(UItem item, View view, int position, float x, float y) {
            if (item.id == ADD) {
                if (sites.size() >= MAX_SITES) {
                    error(t("rss.full", MAX_SITES));
                } else if (!busy) {
                    ask("");
                }
            } else if (item.id == PICTURES) {
                if (item.checked) {
                    Extras.setFeedPictures(currentAccount, false);
                    update();
                } else {
                    showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider()).setTitle(t("pic.always")).setMessage(t("pic.ask"))
                            .setPositiveButton(t("lock.on"), (d, w) -> {
                                Extras.setFeedPictures(currentAccount, true);
                                update();
                            })
                            .setNegativeButton(LocaleController.getString(R.string.Cancel), null).create());
                }
            } else if (item.id >= FIRST && item.id - FIRST < sites.size()) {
                Feeds.setSite(currentAccount, feed, sites.get(item.id - FIRST).id(), !item.checked);
                update();
            }
        }

        @Override
        protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
            if (item.id < FIRST || item.id - FIRST >= sites.size()) {
                return false;
            }
            final Site site = sites.get(item.id - FIRST);
            ItemOptions.makeOptions(this, view)
                    .add(R.drawable.msg_copy, LocaleController.getString(R.string.CopyLink), () -> AndroidUtilities.addToClipboard(site.url))
                    .add(R.drawable.msg_delete, LocaleController.getString(R.string.Delete), true, () -> {
                        put(currentAccount, site.url, null);
                        Feeds.forgetSite(currentAccount, site.url);
                        update();
                    })
                    .show();
            return true;
        }

        private void error(String text) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.error, text).show();
        }

        private void ask(String typed) {
            final Context context = getParentActivity();
            if (context == null) {
                return;
            }
            final EditTextBoldCursor field = new EditTextBoldCursor(context);
            field.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 17);
            field.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
            field.setHintTextColor(getThemedColor(Theme.key_dialogTextGray3));
            field.setCursorColor(getThemedColor(Theme.key_dialogTextBlack));
            field.setHint("https://");
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            field.setBackground(Theme.createEditTextDrawable(context, true));
            field.setText(typed);
            field.setSelection(field.length());
            final FrameLayout frame = new FrameLayout(context);
            frame.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, android.view.Gravity.TOP, 24, 0, 24, 0));
            showDialog(new AlertDialog.Builder(context, getResourceProvider()).setTitle(t("rss.add")).setMessage(t("rss.ask")).setView(frame)
                    .setPositiveButton(LocaleController.getString(R.string.Add), (d, w) -> {
                        AndroidUtilities.hideKeyboard(field);
                        add(field.getText().toString());
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> AndroidUtilities.hideKeyboard(field)).create());
        }

        private void add(String typed) {
            final String address = address(typed);
            if (address == null) {
                error(t(Nostr.hasSecret(typed) ? "rss.secret" : Nostr.isNpub(typed) ? "rss.badNpub" : "rss.badAddress"));
                return;
            }
            if (isOn(address, "reddit.com")) {
                error(t("rss.reddit"));
                return;
            }
            busy = true;
            update();
            final int account = currentAccount;
            find(address, (site, channel, error) -> {
                busy = false;
                if (isFinishing() || Duress.covered()) {
                    update();
                    return;
                }
                if (error == null) {
                    boolean inFeed = site.inFeed;
                    for (Site old : sites(account)) {
                        if (feed != Feeds.GENERAL && old.url.equals(site.url)) {
                            inFeed = old.inFeed;
                        }
                    }
                    put(account, site.url, new Site(site.url, inFeed, site.title));
                    if (feed != Feeds.GENERAL) {
                        Feeds.setSite(account, feed, site.id(), true);
                    }
                }
                update();
                if (error != null) {
                    error(t("rss.failed", error));
                } else {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.done, t("rss.added", site.title)).show();
                }
            });
        }
    }
}
