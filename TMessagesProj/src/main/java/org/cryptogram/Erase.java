package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.UsersSelectActivity;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import androidx.collection.LongSparseArray;

public final class Erase {

    private static final String LIST = "duress_erase_", WORK = "duress_erasing_";
    private static final long AGAIN = 60_000;
    private static final int MAX_PARTS = 1000;
    private static final String[][] TRACES = {
            {"uid", "media_topics", "media_counts_topics", "media_holes_topics", "messages_holes_topics", "scheduled_messages_v2", "unread_push_messages",
                    "randoms_v2", "polls_v2", "webpage_pending_v2", "news_feed_messages", "story_pushes", "dialog_photos", "dialog_photos_count", "user_settings", "users_data"},
            {"did", "topics", "chat_hints"},
            {"dialog_id", "ephemeral_messages", "welcome_messages", "reaction_mentions", "reaction_mentions_topics", "poll_votes_mentions",
                    "poll_votes_mentions_topics", "stories", "stories_counter", "profile_stories"},
    };

    static final class Peer {
        static final char USER = 'u', GROUP = 'g', CHANNEL = 'c';

        final long id, hash;
        final char kind;

        Peer(long id, long hash, char kind) {
            this.id = id;
            this.hash = hash;
            this.kind = kind;
        }

        String encode() {
            return id + ":" + hash + ":" + kind;
        }

        static Peer decode(String text) {
            final String[] parts = text == null ? new String[0] : text.split(":");
            if (parts.length != 3 || parts[2].length() != 1) {
                return null;
            }
            try {
                final Peer peer = new Peer(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2].charAt(0));
                return peer.kind == USER && peer.id > 0 || (peer.kind == GROUP || peer.kind == CHANNEL) && peer.id < 0 ? peer : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    private static final Set<String> running = new HashSet<>();
    private static boolean planned;

    private Erase() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("cryptogram", Activity.MODE_PRIVATE);
    }

    private static long user(int account) {
        return UserConfig.getInstance(account).getClientUserId();
    }

    static Map<Long, Peer> parse(Collection<String> lines) {
        final Map<Long, Peer> peers = new LinkedHashMap<>();
        for (String line : lines) {
            final Peer peer = Peer.decode(line);
            if (peer != null) {
                peers.put(peer.id, peer);
            }
        }
        return peers;
    }

    private static Map<Long, Peer> read(String key, long user) {
        return user == 0 ? new LinkedHashMap<>() : parse(prefs().getStringSet(key + user, Collections.emptySet()));
    }

    static Set<String> write(Collection<Peer> peers) {
        final Set<String> lines = new HashSet<>();
        for (Peer peer : peers) {
            lines.add(peer.encode());
        }
        return lines;
    }

    private static Peer peer(int account, long dialogId) {
        final MessagesController controller = MessagesController.getInstance(account);
        if (dialogId == user(account)) {
            return null;
        }
        if (DialogObject.isUserDialog(dialogId)) {
            final TLRPC.User user = controller.getUser(dialogId);
            return user == null || user.self ? null : new Peer(dialogId, user.access_hash, Peer.USER);
        }
        final TLRPC.Chat chat = DialogObject.isChatDialog(dialogId) ? controller.getChat(-dialogId) : null;
        return chat == null || ChatObject.isMonoForum(chat) ? null : new Peer(dialogId, chat.access_hash, ChatObject.isChannel(chat) ? Peer.CHANNEL : Peer.GROUP);
    }

    public static ArrayList<Long> chosen(int account) {
        final ArrayList<Long> ids = new ArrayList<>(read(LIST, user(account)).keySet());
        ids.removeIf(id -> Hidden.hides(account, id));
        return ids;
    }

    static void choose(int account, Collection<Long> dialogIds) {
        final long user = user(account);
        if (user == 0) {
            return;
        }
        final Map<Long, Peer> before = read(LIST, user);
        final ArrayList<Peer> peers = new ArrayList<>();
        for (long dialogId : dialogIds) {
            final Peer now = peer(account, dialogId), peer = now != null ? now : before.get(dialogId);
            if (peer != null) {
                peers.add(peer);
            }
        }
        for (Peer peer : before.values()) {
            if (Hidden.hides(account, peer.id) && !dialogIds.contains(peer.id)) {
                peers.add(peer);
            }
        }
        prefs().edit().putStringSet(LIST + user, write(peers)).commit();
    }

    public static void ask(BaseFragment fragment) {
        final int account = fragment.getCurrentAccount();
        final AlertDialog dialog = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(t("erase.title")).setMessage(t("erase.text"))
                .setPositiveButton(t("erase.choose"), (d, w) -> {
                    final UsersSelectActivity select = new UsersSelectActivity(true, chosen(account), 0);
                    select.noChatTypes = true;
                    select.allowSelf = false;
                    select.customTitle = t("erase.title");
                    select.setDelegate((ids, flags) -> choose(account, ids));
                    fragment.presentFragment(select);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null).create();
        fragment.showDialog(dialog);
    }

    static void forgetLists() {
        final SharedPreferences.Editor editor = prefs().edit();
        for (String key : prefs().getAll().keySet()) {
            if (key.startsWith(LIST)) {
                editor.remove(key);
            }
        }
        editor.commit();
    }

    static void forget(long user) {
        prefs().edit().remove(LIST + user).remove(WORK + user).commit();
    }

    static void onMigrated(int account, long from, TLRPC.InputChannel to) {
        final long user = user(account);
        for (String key : new String[]{LIST, WORK}) {
            final Map<Long, Peer> peers = read(key, user);
            if (peers.containsKey(from) && !peers.containsKey(-to.channel_id)) {
                peers.put(-to.channel_id, new Peer(-to.channel_id, to.access_hash, Peer.CHANNEL));
                prefs().edit().putStringSet(key + user, write(peers.values())).commit();
                if (key.equals(WORK)) {
                    Duress.hide(account, Collections.singleton(-to.channel_id));
                    resume();
                }
            }
        }
    }

    static void begin() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            final long user = user(a);
            final Map<Long, Peer> list = read(LIST, user);
            if (!UserConfig.getInstance(a).isClientActivated() || list.isEmpty()) {
                continue;
            }
            Duress.hide(a, list.keySet());
            final Map<Long, Peer> work = read(WORK, user);
            for (Peer peer : list.values()) {
                final Peer now = peer(a, peer.id);
                work.put(peer.id, now != null && now.hash != 0 ? now : peer);
            }
            prefs().edit().putStringSet(WORK + user, write(work.values())).remove(LIST + user).commit();
        }
        resume();
    }

    public static void resume() {
        AndroidUtilities.runOnUIThread(() -> {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (!UserConfig.getInstance(a).isClientActivated()) {
                    continue;
                }
                for (Peer peer : read(WORK, user(a)).values()) {
                    if (running.add(user(a) + "/" + peer.id)) {
                        try {
                            clean(a, peer);
                        } catch (Throwable e) {
                            FileLog.e(e);
                        }
                        leave(a, user(a), peer);
                    }
                }
            }
        });
    }

    private static void clean(int account, Peer peer) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        final MessagesController controller = MessagesController.getInstance(account);
        final MediaDataController media = MediaDataController.getInstance(account);
        final long id = peer.id;
        storage.getStorageQueue().postRunnable(() -> {
            deleteFiles(account, storage, id);
            Groups.onDeleting(account, storage.getDatabase(), id, null);
        });
        storage.deleteDialog(id, 0);
        storage.getStorageQueue().postRunnable(() -> {
            for (String[] traces : TRACES) {
                for (int i = 1; i < traces.length; i++) {
                    try {
                        storage.getDatabase().executeFast("DELETE FROM " + traces[i] + " WHERE " + traces[0] + " = " + id).stepThis().dispose();
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                }
            }
        });
        controller.deleteDialog(id, 3);
        if (Groups.touched(account).contains(id)) {
            Groups.forgetChat(account, id);
        }
        final LongSparseArray<TLRPC.DraftMessage> drafts = media.getDrafts().get(id);
        for (int i = drafts == null ? -1 : drafts.size() - 1; i >= 0; i--) {
            media.cleanDraft(id, drafts.keyAt(i), false);
        }
        if (Bookmarks.contains(account, id)) {
            Bookmarks.remove(account, id);
        }
        Feeds.forgetChat(account, id);
        if (peer.kind != Peer.USER) {
            return;
        }
        media.removePeer(id);
        storage.getStorageQueue().postRunnable(() -> {
            final ArrayList<Integer> secret = new ArrayList<>();
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT uid FROM enc_chats WHERE user = " + id);
                while (cursor.next()) {
                    secret.add(cursor.intValue(0));
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                for (int chat : secret) {
                    controller.deleteDialog(DialogObject.makeEncryptedDialogId(chat), 0);
                }
            });
        });
    }

    static boolean isInside(File file, List<File> folders) {
        try {
            final String path = file.getCanonicalPath();
            for (File folder : folders) {
                if (folder != null && path.startsWith(folder.getCanonicalPath() + File.separator)) {
                    return true;
                }
            }
        } catch (IOException e) {
            FileLog.e(e);
        }
        return false;
    }

    private static List<File> ownFolders() {
        final Context context = ApplicationLoader.applicationContext;
        final ArrayList<File> folders = new ArrayList<>();
        folders.add(context.getCacheDir());
        folders.add(context.getFilesDir());
        Collections.addAll(folders, context.getExternalCacheDirs());
        Collections.addAll(folders, context.getExternalFilesDirs(null));
        if (Build.VERSION.SDK_INT < 30) {
            folders.add(new File(Environment.getExternalStorageDirectory(), "Telegram"));
        }
        return folders;
    }

    private static void deleteFiles(int account, MessagesStorage storage, long dialogId) {
        final FileLoader loader = FileLoader.getInstance(account);
        final Set<File> files = new HashSet<>();
        final Set<String> names = new HashSet<>();
        for (String table : new String[]{"messages_v2", "messages_topics", "scheduled_messages_v2"}) {
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT data FROM " + table + " WHERE uid = " + dialogId);
                while (cursor.next()) {
                    final NativeByteBuffer data = cursor.byteBufferValue(0);
                    if (data == null) {
                        continue;
                    }
                    try {
                        final TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        if (message != null) {
                            message.readAttachPath(data, user(account));
                            collect(loader, message, files, names);
                        }
                    } catch (Exception e) {
                        FileLog.e(e);
                    } finally {
                        data.reuse();
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
        }
        final List<File> folders = ownFolders();
        files.removeIf(file -> !isInside(file, folders));
        AndroidUtilities.runOnUIThread(() -> loader.cancelLoadFiles(new ArrayList<>(names)));
        loader.deleteFiles(new ArrayList<>(files), 2);
    }

    private static void collect(FileLoader loader, TLRPC.Message message, Set<File> files, Set<String> names) {
        final ArrayList<TLObject> parts = new ArrayList<>();
        final TLRPC.Document document = MessageObject.getDocument(message);
        final TLRPC.Photo photo = MessageObject.getPhoto(message);
        if (document != null && !MessageObject.isStickerDocument(document) && !MessageObject.isAnimatedStickerDocument(document, true)) {
            parts.add(document);
            parts.addAll(document.thumbs);
        }
        if (photo != null) {
            parts.addAll(photo.sizes);
        }
        for (TLObject part : parts) {
            if (part instanceof TLRPC.PhotoSize && ((TLRPC.PhotoSize) part).location == null) {
                continue;
            }
            final String name = FileLoader.getAttachFileName(part);
            if (name != null && !name.isEmpty()) {
                names.add(name);
                files.add(loader.getPathToAttach(part, false));
                files.add(loader.getPathToAttach(part, true));
            }
        }
        if (message.attachPath != null && !message.attachPath.isEmpty()) {
            files.add(new File(message.attachPath));
        }
    }

    static TLObject request(Peer peer, boolean history) {
        if (peer.kind == Peer.CHANNEL) {
            final TLRPC.TL_channels_leaveChannel req = new TLRPC.TL_channels_leaveChannel();
            req.channel = new TLRPC.TL_inputChannel();
            req.channel.channel_id = -peer.id;
            req.channel.access_hash = peer.hash;
            return req;
        }
        if (peer.kind == Peer.GROUP && !history) {
            final TLRPC.TL_messages_deleteChatUser req = new TLRPC.TL_messages_deleteChatUser();
            req.chat_id = -peer.id;
            req.user_id = new TLRPC.TL_inputUserSelf();
            return req;
        }
        final TLRPC.TL_messages_deleteHistory req = new TLRPC.TL_messages_deleteHistory();
        if (peer.kind == Peer.GROUP) {
            req.peer = new TLRPC.TL_inputPeerChat();
            req.peer.chat_id = -peer.id;
        } else {
            req.peer = new TLRPC.TL_inputPeerUser();
            req.peer.user_id = peer.id;
            req.peer.access_hash = peer.hash;
        }
        req.max_id = Integer.MAX_VALUE;
        return req;
    }

    static boolean isFinal(TLRPC.TL_error error) {
        return error.code == 400 || error.code == 403 || error.code == 404 || error.code == 406;
    }

    private static void send(int account, TLObject request, RequestDelegate answer) {
        ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> answer.run(response, error)));
    }

    private static void leave(int account, long user, Peer peer) {
        if (peer.kind == Peer.USER) {
            history(account, user, peer, 0);
            return;
        }
        send(account, request(peer, false), (response, error) -> {
            if (error != null && !isFinal(error)) {
                later(user, peer);
                return;
            }
            if (response instanceof TLRPC.Updates) {
                MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
            }
            if (peer.kind == Peer.GROUP) {
                history(account, user, peer, 0);
            } else {
                finish(account, user, peer);
            }
        });
    }

    private static void history(int account, long user, Peer peer, int part) {
        send(account, request(peer, true), (response, error) -> {
            if (error != null && !isFinal(error)) {
                later(user, peer);
                return;
            }
            if (response instanceof TLRPC.TL_messages_affectedHistory) {
                final TLRPC.TL_messages_affectedHistory done = (TLRPC.TL_messages_affectedHistory) response;
                MessagesController.getInstance(account).processNewDifferenceParams(-1, done.pts, -1, done.pts_count);
                if (done.offset > 0) {
                    if (part < MAX_PARTS) {
                        history(account, user, peer, part + 1);
                    } else {
                        later(user, peer);
                    }
                    return;
                }
            }
            finish(account, user, peer);
        });
    }

    private static void later(long user, Peer peer) {
        running.remove(user + "/" + peer.id);
        if (!planned) {
            planned = true;
            AndroidUtilities.runOnUIThread(() -> {
                planned = false;
                resume();
            }, AGAIN);
        }
    }

    private static void finish(int account, long user, Peer peer) {
        AndroidUtilities.runOnUIThread(() -> {
            running.remove(user + "/" + peer.id);
            if (user(account) != user) {
                return;
            }
            try {
                clean(account, peer);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            final Map<Long, Peer> work = read(WORK, user);
            work.remove(peer.id);
            final SharedPreferences.Editor editor = prefs().edit();
            if (work.isEmpty()) {
                editor.remove(WORK + user);
            } else {
                editor.putStringSet(WORK + user, write(work.values()));
            }
            editor.commit();
        }, 1000);
    }
}
