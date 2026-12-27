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

/** Small settings of Cryptogram that have nothing to do with the encryption. */
public final class Extras {

    private Extras() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram_extras", Activity.MODE_PRIVATE);
    }

    /** Stars under posts are sent without a name unless the user has chosen otherwise for that very post. */
    public static boolean anonymousStars() {
        return prefs().getBoolean("anonymous_stars", true);
    }

    public static void setAnonymousStars(boolean value) {
        prefs().edit().putBoolean("anonymous_stars", value).apply();
    }

    /**
     * "Hide my name" is switched on beforehand for a new gift; it can be switched off for that very gift. The name is hidden
     * from others only: Telegram always shows it to the one who gets the gift. Off with the spare passcode, as in Telegram.
     */
    public static boolean anonymousGifts() {
        return anonymousGiftsChosen() && !Duress.isActive();
    }

    private static boolean anonymousGiftsChosen() {
        return prefs().getBoolean("anonymous_gifts", true);
    }

    public static void setAnonymousGifts(boolean value) {
        prefs().edit().putBoolean("anonymous_gifts", value).apply();
    }

    /** The circles with stories above the list of chats. */
    public static boolean showStories() {
        return prefs().getBoolean("show_stories", false) && !Duress.isActive(); // the circles would show who is hidden
    }

    public static void setShowStories(boolean value) {
        prefs().edit().putBoolean("show_stories", value).apply();
    }

    // ---- the feed of channels: only on this phone, for every user of the app separately ----

    private static String feedKey(String name, int account) {
        return "feed_" + name + "_" + org.telegram.messenger.UserConfig.getInstance(account).getClientUserId();
    }

    /** Channels (dialog ids) the user does not want in the feed. */
    public static java.util.HashSet<String> feedHidden(int account) {
        return new java.util.HashSet<>(prefs().getStringSet(feedKey("hidden", account), java.util.Collections.emptySet()));
    }

    public static void setFeedHidden(int account, java.util.Set<String> dialogIds) {
        prefs().edit().putStringSet(feedKey("hidden", account), new java.util.HashSet<>(dialogIds)).apply();
    }

    /** Where the user stopped reading, null if at the top. */
    public static String feedPlace(int account) {
        return prefs().getString(feedKey("place", account), null);
    }

    public static void setFeedPlace(int account, String place) {
        prefs().edit().putString(feedKey("place", account), place).apply();
    }

    /** See Bookmarks. */
    static String bookmarks(int account) {
        return prefs().getString(feedKey("marks", account), "");
    }

    static void setBookmarks(int account, String text) {
        prefs().edit().putString(feedKey("marks", account), text).apply();
    }

    /** See Rss. */
    static String sites(int account) {
        return prefs().getString(feedKey("sites", account), "");
    }

    static void setSites(int account, String text) {
        prefs().edit().putString(feedKey("sites", account), text).apply();
    }

    /** This account has logged out. */
    public static void forgetFeed(long userId) {
        SharedPreferences.Editor editor = prefs().edit();
        for (String name : new String[]{"hidden", "place", "marks", "sites"}) {
            editor.remove("feed_" + name + "_" + userId);
        }
        editor.apply();
        Bookmarks.forget();
    }

    /** The last account has logged out: its channels are nobody's business. */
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

    /** No bottom panel, no glass and blur. Off with the spare passcode: there it has to be the usual Telegram. Called for every frame. */
    public static boolean simpleLook() {
        Boolean value = simpleLook;
        if (value == null) {
            simpleLook = value = prefs().getBoolean("simple_look", false);
        }
        return value && !Duress.isActive();
    }

    /** The screens have to be built again after it. */
    public static void setSimpleLook(boolean value) {
        simpleLook = value;
        prefs().edit().putBoolean("simple_look", value).apply();
    }

    private static volatile Boolean cyberLook;

    /** The colours of Cryptogram over the chosen theme, see {@link Cyber}. Off with the spare passcode. Called for every colour. */
    public static boolean cyberLook() {
        return cyberChosen() && !Duress.isActive();
    }

    /** Also true with the spare passcode. */
    public static boolean cyberChosen() {
        Boolean value = cyberLook;
        if (value == null) {
            cyberLook = value = prefs().getBoolean("cyber_look", false);
        }
        return value;
    }

    /** The colours have to be refreshed after it. */
    public static void setCyberLook(boolean value) {
        cyberLook = value;
        prefs().edit().putBoolean("cyber_look", value).apply();
    }

    /** With a passcode the app locks itself after five minutes, not after an hour as in Telegram. */
    public static final int AUTO_LOCK = 5 * 60;

    /** Telegram's hour was saved without asking anyone, so it is replaced once; what the user chooses later stays. */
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

    /** Reactions are never encrypted, so in chats with the lock they are off unless the user has allowed them. */
    public static boolean lockedReactions() {
        return prefs().getBoolean("locked_reactions", false);
    }

    public static void setLockedReactions(boolean value) {
        prefs().edit().putBoolean("locked_reactions", value).apply();
    }

    /** What is written in the messages, for all chats: a watch or another app may read notifications. */
    public static boolean notificationText() {
        return prefs().getBoolean("notification_text", false);
    }

    public static void setNotificationText(boolean value) {
        prefs().edit().putBoolean("notification_text", value).apply();
    }

    /** A missed call has no text to hide, and it must not look like a message. */
    public static boolean hidesText(org.telegram.messenger.MessageObject message) {
        return !notificationText() && !(message.messageOwner.action instanceof TLRPC.TL_messageActionPhoneCall);
    }

    /** Ask before opening any link, see {@link Links}. */
    public static boolean confirmLinks() {
        return prefs().getBoolean("confirm_links", true);
    }

    public static void setConfirmLinks(boolean value) {
        prefs().edit().putBoolean("confirm_links", value).apply();
    }

    /** See {@link Ask}. Off with the spare passcode: the usual Telegram does not ask. */
    public static boolean askFirst() {
        return prefs().getBoolean("ask_first", true) && !Duress.isActive();
    }

    public static void setAskFirst(boolean value) {
        prefs().edit().putBoolean("ask_first", value).apply();
    }

    private static volatile Boolean html;

    /**
     * Messages with a program inside (Telegram's widgets): they start by themselves, so nothing of them runs until the
     * user has allowed it. The same with the spare passcode: Telegram's own switch leaves the same empty place.
     */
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
            org.telegram.utils.twidget.WidgetMedia.onKillSwitch(); // stops those that are running
        }
    }

    /** What stands in place of such a message, null for nothing. */
    public static String htmlNote() {
        return html() || Duress.isActive() ? null : Lang.t("html.note");
    }

    /** The app is locked together with the screen of the phone, not only after some minutes. */
    public static boolean lockWithScreen() {
        return prefs().getBoolean("lock_with_screen", false);
    }

    public static void setLockWithScreen(boolean value) {
        prefs().edit().putBoolean("lock_with_screen", value).apply();
    }

    /** Also under the spare passcode: locking looks the same there, and the way back leads through it. */
    public static void onScreenOff() {
        if (!lockWithScreen() || org.telegram.messenger.SharedConfig.passcodeHash.length() == 0 || org.telegram.messenger.SharedConfig.appLocked) {
            return;
        }
        org.telegram.messenger.SharedConfig.appLocked = true;
        org.telegram.messenger.SharedConfig.saveConfig();
        final org.telegram.ui.LaunchActivity screen = org.telegram.ui.LaunchActivity.instance;
        if (screen != null && !screen.isFinishing() && !screen.isDestroyed()) {
            screen.showPasscodeActivity(true, false, -1, -1, null, null); // now, so that nothing is seen when the screen is on again
        } else {
            WebTraces.onLock();
        }
    }

    /** Unsent text is not uploaded, see {@link Drafts}. */
    public static boolean draftsHere() {
        return prefs().getBoolean("drafts_here", true);
    }

    public static void setDraftsHere(boolean value) {
        prefs().edit().putBoolean("drafts_here", value).apply();
    }

    /** See {@link CleanLinks}. Off with the spare passcode: the usual Telegram pastes a link as it is. */
    public static boolean cleanLinks() {
        return prefs().getBoolean("clean_links", true) && !Duress.isActive();
    }

    public static void setCleanLinks(boolean value) {
        prefs().edit().putBoolean("clean_links", value).apply();
    }

    /** See {@link WebTraces}. */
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

    /** Telegram's AI editor and summaries: the text is worked on by Telegram's servers. */
    public static boolean ai() {
        return prefs().getBoolean("telegram_ai", true);
    }

    public static void setAi(boolean value) {
        prefs().edit().putBoolean("telegram_ai", value).apply();
    }

    /** The buttons are hidden as well; this is the last door, for a button that a new version of Telegram may add. */
    public static boolean refusesRequest(org.telegram.tgnet.TLObject request) {
        return (request instanceof TLRPC.TL_messages_composeMessageWithAI || request instanceof TLRPC.TL_messages_composeRichMessageWithAI
                || request instanceof TLRPC.TL_messages_summarizeText) && !ai();
    }

    /** While the phone or the app is locked, the buttons of the player must not play what somebody has said to the user. */
    public static boolean refusesPlay(org.telegram.messenger.MessageObject message) {
        if (!message.isVoice() && !message.isRoundVideo()) {
            return false;
        }
        final android.app.KeyguardManager keyguard = (android.app.KeyguardManager) ApplicationLoader.applicationContext.getSystemService(android.content.Context.KEYGUARD_SERVICE);
        return org.telegram.messenger.SharedConfig.appLocked || keyguard != null && keyguard.isKeyguardLocked() && keyguard.isKeyguardSecure();
    }

    /** The app goes into the background. */
    public static void onLeave() {
        Backups.onLeave();
    }

    private static final HashSet<Long> hidingPhone = new HashSet<>();

    /**
     * Once for every account: nobody sees the phone number, only contacts find the account by it.
     * These rules live on the server. After that they are the user's own business and are never touched again.
     */
    public static void hidePhones() {
        Backups.tidy();
        KeepAlive.onList();
        if (Duress.isActive()) {
            return;
        }
        BackupHints.onList();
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
                    // people the user has allowed by hand stay allowed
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

    /** On an error nothing is remembered, so the next opening of the chat list tries again. */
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
