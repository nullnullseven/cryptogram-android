package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.content.SharedPreferences;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.Components.BulletinFactory;

import java.util.HashSet;

public final class Extras {

    private Extras() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_extras", Activity.MODE_PRIVATE);
    }

    public static boolean anonymousStars() {
        return prefs().getBoolean("anonymous_stars", true);
    }

    public static void setAnonymousStars(boolean value) {
        prefs().edit().putBoolean("anonymous_stars", value).apply();
    }

    public static boolean anonymousGifts() {
        return anonymousGiftsChosen() && !Duress.isActive();
    }

    private static boolean anonymousGiftsChosen() {
        return prefs().getBoolean("anonymous_gifts", true);
    }

    public static void setAnonymousGifts(boolean value) {
        prefs().edit().putBoolean("anonymous_gifts", value).apply();
    }

    public static boolean showStories() {
        return prefs().getBoolean("show_stories", false) && !Duress.isActive();
    }

    public static void setShowStories(boolean value) {
        prefs().edit().putBoolean("show_stories", value).apply();
    }

    private static String feedKey(String name, int account) {
        return Feeds.key(name, account, Feeds.GENERAL);
    }

    public static java.util.HashSet<String> feedHidden(int account) {
        return new java.util.HashSet<>(prefs().getStringSet(feedKey("hidden", account), java.util.Collections.emptySet()));
    }

    public static void setFeedHidden(int account, java.util.Set<String> dialogIds) {
        prefs().edit().putStringSet(feedKey("hidden", account), new java.util.HashSet<>(dialogIds)).apply();
    }

    public static String feedPlace(int account, int feed) {
        return prefs().getString(Feeds.key("place", account, feed), null);
    }

    public static void setFeedPlace(int account, int feed, String place) {
        prefs().edit().putString(Feeds.key("place", account, feed), place).apply();
    }

    static String bookmarks(int account) {
        return prefs().getString(feedKey("marks", account), "");
    }

    static void setBookmarks(int account, String text) {
        prefs().edit().putString(feedKey("marks", account), text).apply();
    }

    static String sites(int account) {
        return prefs().getString(feedKey("sites", account), "");
    }

    static void setSites(int account, String text) {
        prefs().edit().putString(feedKey("sites", account), text).apply();
    }

    static String feedStops(int account, int feed) {
        return prefs().getString(Feeds.key("stops", account, feed), "");
    }

    static void setFeedStops(int account, int feed, String text) {
        prefs().edit().putString(Feeds.key("stops", account, feed), text).apply();
    }

    static String feedStarts(int account, int feed) {
        return prefs().getString(Feeds.key("starts", account, feed), "");
    }

    static void setFeedStarts(int account, int feed, String text) {
        prefs().edit().putString(Feeds.key("starts", account, feed), text).apply();
    }

    static boolean feedPictures(int account) {
        return prefs().getBoolean(feedKey("pictures", account), false);
    }

    static void setFeedPictures(int account, boolean value) {
        prefs().edit().putBoolean(feedKey("pictures", account), value).apply();
    }

    static int feedDays(int account, int feed) {
        return prefs().getInt(Feeds.key("days", account, feed), 2);
    }

    static void setFeedDays(int account, int feed, int days) {
        prefs().edit().putInt(Feeds.key("days", account, feed), days).apply();
    }

    public static void forgetFeed(long userId) {
        SharedPreferences.Editor editor = prefs().edit();
        for (String key : prefs().getAll().keySet()) {
            if (key.startsWith("feed_") && key.endsWith("_" + userId)) {
                editor.remove(key);
            }
        }
        editor.apply();
        Bookmarks.forget();
        Erase.forget(userId);
    }

    static void forgetFeed() {
        Bookmarks.forget();
        SharedPreferences.Editor editor = prefs().edit();
        for (String key : prefs().getAll().keySet()) {
            if (key.startsWith("feed_")) {
                editor.remove(key);
            }
        }
        editor.apply();
    }

    private static volatile Boolean simpleLook;

    public static boolean simpleLook() {
        Boolean value = simpleLook;
        if (value == null) {
            simpleLook = value = prefs().getBoolean("simple_look", false);
        }
        return value && !Duress.isActive();
    }

    public static void setSimpleLook(boolean value) {
        simpleLook = value;
        prefs().edit().putBoolean("simple_look", value).apply();
    }

    private static volatile Boolean cyberLook;

    public static boolean cyberLook() {
        return cyberChosen() && !Duress.isActive();
    }

    public static boolean cyberChosen() {
        Boolean value = cyberLook;
        if (value == null) {
            cyberLook = value = prefs().getBoolean("cyber_look", false);
        }
        return value;
    }

    public static void setCyberLook(boolean value) {
        cyberLook = value;
        prefs().edit().putBoolean("cyber_look", value).apply();
    }

    public static final int AUTO_LOCK = 5 * 60;

    public static int autoLock(SharedPreferences config) {
        int value = config.getInt("autoLockIn", AUTO_LOCK);
        if (!prefs().getBoolean("auto_lock_replaced", false)) {
            if (value == 60 * 60) {
                value = AUTO_LOCK;
                config.edit().putInt("autoLockIn", value).commit();
            }
            prefs().edit().putBoolean("auto_lock_replaced", true).apply();
        }
        return value;
    }

    public static boolean lockedReactions() {
        return prefs().getBoolean("locked_reactions", false);
    }

    public static void setLockedReactions(boolean value) {
        prefs().edit().putBoolean("locked_reactions", value).apply();
    }

    public static boolean lockedAnimations() {
        return prefs().getBoolean("locked_animations", false);
    }

    public static void setLockedAnimations(boolean value) {
        prefs().edit().putBoolean("locked_animations", value).apply();
    }

    public static boolean showIds() {
        return prefs().getBoolean("show_ids", false);
    }

    public static void setShowIds(boolean value) {
        prefs().edit().putBoolean("show_ids", value).apply();
    }

    public static boolean showsIds() {
        return showIds() && !Duress.isActive();
    }

    public static String peerId(long user, org.telegram.tgnet.TLRPC.Chat chat) {
        return Long.toString(user != 0 || chat == null ? user : org.telegram.messenger.ChatObject.isChannel(chat) ? -1000000000000L - chat.id : -chat.id);
    }

    public static boolean notificationText() {
        return prefs().getBoolean("notification_text", false);
    }

    public static void setNotificationText(boolean value) {
        prefs().edit().putBoolean("notification_text", value).apply();
    }

    public static boolean hidesText(org.telegram.messenger.MessageObject message) {
        return !notificationText() && !(message.messageOwner.action instanceof TLRPC.TL_messageActionPhoneCall);
    }

    public static boolean linksInside() {
        return prefs().getBoolean("links_inside", false);
    }

    public static void setLinksInside(boolean value) {
        prefs().edit().putBoolean("links_inside", value).apply();
    }

    public static boolean confirmLinks() {
        return prefs().getBoolean("confirm_links", true);
    }

    public static void setConfirmLinks(boolean value) {
        prefs().edit().putBoolean("confirm_links", value).apply();
    }

    public static final int CAMERA_LAST = 0, CAMERA_FRONT = 1, CAMERA_REAR = 2, CAMERA_ASK = 3;

    public static int roundCamera() {
        return Duress.isActive() ? CAMERA_LAST : prefs().getInt("round_camera", CAMERA_LAST);
    }

    public static CharSequence[] cameraNames() {
        return new CharSequence[]{Lang.t("cam.last"), Lang.t("cam.front"), Lang.t("cam.rear"), Lang.t("cam.ask")};
    }

    public static void setRoundCamera(int value) {
        prefs().edit().putInt("round_camera", value).apply();
    }

    public static boolean askCalls() {
        return prefs().getBoolean("ask_calls", true) && !Duress.isActive();
    }

    public static void setAskCalls(boolean value) {
        prefs().edit().putBoolean("ask_calls", value).apply();
    }

    public static boolean hidesBlocked() {
        return prefs().getBoolean("hide_blocked", false) && !Duress.isActive();
    }

    public static void setHidesBlocked(boolean value) {
        prefs().edit().putBoolean("hide_blocked", value).apply();
    }

    static boolean openTold() {
        return prefs().getBoolean("open_told", false);
    }

    static void setOpenTold() {
        prefs().edit().putBoolean("open_told", true).apply();
    }

    public static boolean askFirst() {
        return prefs().getBoolean("ask_first", true) && !Duress.isActive();
    }

    public static void setAskFirst(boolean value) {
        prefs().edit().putBoolean("ask_first", value).apply();
    }

    private static volatile Boolean html;

    public static boolean html() {
        Boolean value = html;
        if (value == null) {
            html = value = prefs().getBoolean("html_on", false);
        }
        return value;
    }

    public static void setHtml(boolean value) {
        html = value;
        prefs().edit().putBoolean("html_on", value).apply();
        if (value) {
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> org.telegram.utils.twidget.WidgetSandboxSession.prewarmEngine(ApplicationLoader.applicationContext));
        } else {
            org.telegram.utils.twidget.WidgetMedia.onKillSwitch();
        }
    }

    public static String htmlNote() {
        return html() || Duress.isActive() ? null : Lang.t("html.note");
    }

    public static boolean lockWithScreen() {
        return prefs().getBoolean("lock_with_screen", false);
    }

    public static void setLockWithScreen(boolean value) {
        prefs().edit().putBoolean("lock_with_screen", value).apply();
    }

    public static void onScreenOff() {
        if (!lockWithScreen() || org.telegram.messenger.SharedConfig.passcodeHash.length() == 0 || org.telegram.messenger.SharedConfig.appLocked) {
            return;
        }
        org.telegram.messenger.SharedConfig.appLocked = true;
        org.telegram.messenger.SharedConfig.saveConfig();
        final org.telegram.ui.LaunchActivity screen = org.telegram.ui.LaunchActivity.instance;
        if (screen != null && !screen.isFinishing() && !screen.isDestroyed()) {
            screen.showPasscodeActivity(true, false, -1, -1, null, null);
        } else {
            WebTraces.onLock();
        }
    }

    public static boolean draftsHere() {
        return prefs().getBoolean("drafts_here", true);
    }

    public static void setDraftsHere(boolean value) {
        prefs().edit().putBoolean("drafts_here", value).apply();
    }

    public static boolean showsSheet(int account, org.telegram.ui.ChatActivity chat) {
        return chat != null && chat.getChatMode() == 0 && !chat.isSecretChat() && !org.telegram.messenger.UserObject.isBot(chat.getCurrentUser())
                && org.telegram.messenger.MessagesController.getInstance(account).richEditorAvailable() && !Duress.isActive();
    }

    public static boolean sheetFirst() {
        return prefs().getBoolean("sheet_first", false) && !Duress.isActive();
    }

    public static void setSheetFirst(boolean value) {
        prefs().edit().putBoolean("sheet_first", value).apply();
    }

    public static boolean cleanLinks() {
        return prefs().getBoolean("clean_links", true) && !Duress.isActive();
    }

    public static void setCleanLinks(boolean value) {
        prefs().edit().putBoolean("clean_links", value).apply();
    }

    public static boolean cleanFiles() {
        return prefs().getBoolean("clean_files", true);
    }

    public static void setCleanFiles(boolean value) {
        prefs().edit().putBoolean("clean_files", value).apply();
    }

    public static boolean lockedShots() {
        return prefs().getBoolean("locked_shots", false);
    }

    public static void setLockedShots(boolean value) {
        prefs().edit().putBoolean("locked_shots", value).apply();
    }

    public static boolean wipeWeb() {
        return prefs().getBoolean("wipe_web", true);
    }

    public static void setWipeWeb(boolean value) {
        prefs().edit().putBoolean("wipe_web", value).apply();
    }

    static boolean webUsed() {
        return prefs().getBoolean("web_used", true);
    }

    static void setWebUsed(boolean value) {
        prefs().edit().putBoolean("web_used", value).commit();
    }

    public static void stopLoadingFiles(SharedPreferences settings) {
        if (settings.getBoolean("cryptogram_files", false)) {
            return;
        }
        final SharedPreferences.Editor editor = settings.edit().putBoolean("cryptogram_files", true);
        for (String key : new String[]{"preset1", "preset2", "mobilePreset", "wifiPreset"}) {
            final String preset = settings.getString(key, null);
            if (preset != null) {
                editor.putString(key, withoutFiles(preset));
            }
        }
        editor.apply();
    }

    static String withoutFiles(String preset) {
        return preset.startsWith("13_13_13_13_") ? "5_5_5_5_" + preset.substring(12) : preset;
    }

    public static boolean translatesOffline() {
        return prefs().getBoolean("translate_offline", false);
    }

    public static void setTranslatesOffline(boolean value) {
        prefs().edit().putBoolean("translate_offline", value).apply();
    }

    public static boolean ai() {
        return prefs().getBoolean("telegram_ai", true);
    }

    public static void setAi(boolean value) {
        prefs().edit().putBoolean("telegram_ai", value).apply();
    }

    public static boolean refusesRequest(org.telegram.tgnet.TLObject request) {
        return (request instanceof TLRPC.TL_messages_composeMessageWithAI || request instanceof TLRPC.TL_messages_composeRichMessageWithAI
                || request instanceof TLRPC.TL_messages_summarizeText) && !ai()
                || request instanceof TLRPC.TL_messages_reportReadMetrics || request instanceof TLRPC.TL_messages_reportFeedEvents
                || request instanceof TLRPC.TL_messages_reportMusicListen || request instanceof TLRPC.TL_help_saveAppLog
                || request instanceof org.telegram.tgnet.tl.TL_phone.saveCallDebug || request instanceof org.telegram.tgnet.tl.TL_phone.saveCallLog
                || request instanceof TL_account.reportSimBindDiagnostics || request instanceof TL_account.reportSimState;
    }

    public static boolean refusesPlay(org.telegram.messenger.MessageObject message) {
        if (!message.isVoice() && !message.isRoundVideo()) {
            return false;
        }
        final android.app.KeyguardManager keyguard = (android.app.KeyguardManager) ApplicationLoader.applicationContext.getSystemService(android.content.Context.KEYGUARD_SERVICE);
        return org.telegram.messenger.SharedConfig.appLocked || keyguard != null && keyguard.isKeyguardLocked() && keyguard.isKeyguardSecure();
    }

    public static void onLeave() {
        Backups.onLeave();
    }

    private static final HashSet<Long> hidingPhone = new HashSet<>();

    private static void forgetCallLogs() {
        Utilities.globalQueue.postRunnable(() -> {
            Vault.tidy();
            final java.io.File[] logs = new java.io.File(ApplicationLoader.applicationContext.getCacheDir(), "voip_logs").listFiles();
            if (logs != null) {
                for (java.io.File log : logs) {
                    log.delete();
                }
            }
        });
    }

    public static void hidePhones() {
        Backups.tidy();
        forgetCallLogs();
        KeepAlive.onList();
        if (Duress.isActive()) {
            return;
        }
        Updates.onList();
        BackupHints.onList();
        Phones.show();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.isValidAccount(a)) {
                continue;
            }
            Backups.touch(a);
            final long userId = UserConfig.getInstance(a).getClientUserId();
            if (userId != 0 && !prefs().getBoolean("phone_hidden_" + userId, false) && hidingPhone.add(userId)) {
                hidePhone(a, userId);
            }
        }
    }

    private static void hidePhone(int account, long userId) {
        final TL_account.getPrivacy get = new TL_account.getPrivacy();
        get.key = new TLRPC.TL_inputPrivacyKeyPhoneNumber();
        request(account, userId, get, current -> {
            boolean nobody = false, contacts = false;
            final TL_account.setPrivacy set = new TL_account.setPrivacy();
            set.key = new TLRPC.TL_inputPrivacyKeyPhoneNumber();
            for (TLRPC.PrivacyRule rule : current.rules) {
                if (rule instanceof TLRPC.TL_privacyValueDisallowAll) {
                    nobody = true;
                } else if (rule instanceof TLRPC.TL_privacyValueAllowContacts) {
                    contacts = true;
                } else if (rule instanceof TLRPC.TL_privacyValueAllowUsers) {
                    final TLRPC.TL_inputPrivacyValueAllowUsers users = new TLRPC.TL_inputPrivacyValueAllowUsers();
                    for (long id : ((TLRPC.TL_privacyValueAllowUsers) rule).users) {
                        final TLRPC.User user = MessagesController.getInstance(account).getUser(id);
                        if (user != null) {
                            users.users.add(MessagesController.getInstance(account).getInputUser(user));
                        }
                    }
                    if (!users.users.isEmpty()) {
                        set.rules.add(users);
                    }
                } else if (rule instanceof TLRPC.TL_privacyValueAllowChatParticipants) {
                    final TLRPC.TL_inputPrivacyValueAllowChatParticipants chats = new TLRPC.TL_inputPrivacyValueAllowChatParticipants();
                    chats.chats.addAll(((TLRPC.TL_privacyValueAllowChatParticipants) rule).chats);
                    set.rules.add(chats);
                }
            }
            if (nobody && !contacts) {
                hideFromSearch(account, userId, false);
                return;
            }
            set.rules.add(new TLRPC.TL_inputPrivacyValueDisallowAll());
            request(account, userId, set, saved -> {
                ContactsController.getInstance(account).setPrivacyRules(saved.rules, ContactsController.PRIVACY_RULES_TYPE_PHONE);
                hideFromSearch(account, userId, true);
            });
        });
    }

    private static void hideFromSearch(int account, long userId, boolean tell) {
        final TL_account.setPrivacy set = new TL_account.setPrivacy();
        set.key = new TLRPC.TL_inputPrivacyKeyAddedByPhone();
        set.rules.add(new TLRPC.TL_inputPrivacyValueAllowContacts());
        request(account, userId, set, saved -> {
            ContactsController.getInstance(account).setPrivacyRules(saved.rules, ContactsController.PRIVACY_RULES_TYPE_ADDED_BY_PHONE);
            prefs().edit().putBoolean("phone_hidden_" + userId, true).apply();
            hidingPhone.remove(userId);
            if (tell && !Duress.covered()) {
                BulletinFactory.global().createSimpleBulletin(R.raw.contact_check, t("phone.hidden"), t("phone.hiddenText")).show();
            }
        });
    }

    private static void request(int account, long userId, org.telegram.tgnet.TLObject req, Utilities.Callback<TL_account.privacyRules> done) {
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TL_account.privacyRules) || UserConfig.getInstance(account).getClientUserId() != userId) {
                hidingPhone.remove(userId);
                return;
            }
            final TL_account.privacyRules rules = (TL_account.privacyRules) response;
            MessagesController.getInstance(account).putUsers(rules.users, false);
            MessagesController.getInstance(account).putChats(rules.chats, false);
            done.run(rules);
        }));
    }
}
