package org.cryptogram;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class Search {

    private static final int PART = 500, MOST = 500;

    private Search() {}

    public interface Callback {
        boolean wanted();
        void done(ArrayList<MessageObject> messages);
    }

    private static final class Hit {
        long from;
        int id;
        String text;
    }

    private static final class Task {
        int account;
        long dialogId, topic, from;
        String query;
        String[] words;
        ReactionsLayoutInBubble.VisibleReaction tag;
        Callback callback;
        final Map<String, Hit> hits = new HashMap<>();
        final TreeMap<Integer, TLRPC.Message> found = new TreeMap<>(Collections.reverseOrder());
    }

    public static boolean isLocal(int account, long dialogId) {
        return Groups.opens(account, dialogId);
    }

    public static void run(int account, long dialogId, String query, long topic, long from, ReactionsLayoutInBubble.VisibleReaction tag, Callback callback) {
        final Task task = new Task();
        task.account = account;
        task.dialogId = dialogId;
        task.topic = topic;
        task.from = from;
        task.tag = tag;
        task.query = query;
        task.words = words(query);
        task.callback = callback;
        if (task.words.length == 0 && from == 0) {
            callback.done(new ArrayList<>());
            return;
        }
        Utilities.searchQueue.postRunnable(() -> {
            try {
                final GroupCrypto crypto = Groups.crypto(account);
                if (crypto != null) {
                    crypto.eachText(dialogId, (name, author, id, file, body) -> {
                        final String text = file ? caption(body) : new String(body, StandardCharsets.UTF_8);
                        if (text != null && (from == 0 || from == author) && matches(text, task.words)) {
                            final Hit hit = new Hit();
                            hit.from = author;
                            hit.id = id;
                            hit.text = text;
                            task.hits.put(name, hit);
                        }
                        return callback.wanted();
                    });
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            scan(task, Groups.crypto(account), Integer.MAX_VALUE);
        });
    }

    static String[] words(String query) {
        final List<String> words = new ArrayList<>();
        for (String word : FeedActivity.simple(query == null ? "" : query).trim().split("\\s+")) {
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        return words.toArray(new String[0]);
    }

    static boolean matches(String text, String[] words) {
        final String plain = FeedActivity.simple(text);
        for (String word : words) {
            if (!plain.contains(word)) {
                return false;
            }
        }
        return true;
    }

    private static String caption(byte[] body) {
        final FileCrypto.Info info = FileCrypto.Info.decode(body);
        return info == null ? null : info.caption.isEmpty() || info.name.isEmpty() ? info.caption + info.name : info.caption + "\n" + info.name;
    }

    private static void scan(Task task, GroupCrypto crypto, int before) {
        final MessagesStorage storage = MessagesStorage.getInstance(task.account);
        storage.getStorageQueue().postRunnable(() -> {
            if (!task.callback.wanted()) {
                return;
            }
            final ArrayList<TLRPC.Message> messages = new ArrayList<>();
            int last = 0, count = 0;
            SQLiteCursor cursor = null;
            try {
                final long self = UserConfig.getInstance(task.account).getClientUserId();
                cursor = storage.getDatabase().queryFinalized("SELECT data, mid FROM messages_v2 WHERE uid = " + task.dialogId + " AND mid > 0 AND mid < " + before + " ORDER BY mid DESC LIMIT " + PART);
                while (cursor.next()) {
                    count++;
                    last = cursor.intValue(1);
                    final NativeByteBuffer data = cursor.byteBufferValue(0);
                    if (data != null) {
                        final TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        if (message != null) {
                            message.readAttachPath(data, self);
                            message.id = last;
                            message.dialog_id = task.dialogId;
                            messages.add(message);
                        }
                        data.reuse();
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
                count = 0;
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            final boolean more = count == PART;
            final int next = last;
            Utilities.searchQueue.postRunnable(() -> {
                for (TLRPC.Message message : messages) {
                    try {
                        check(task, crypto, message);
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
                if (more && task.found.size() < MOST) {
                    scan(task, crypto, next);
                } else {
                    finish(task, more ? next : 0);
                }
            });
        });
    }

    private static void check(Task task, GroupCrypto crypto, TLRPC.Message message) {
        final String text = message.message;
        if (text == null || text.isEmpty() || message instanceof TLRPC.TL_messageEmpty || message.action != null) {
            return;
        }
        boolean good;
        if (!Groups.isOurs(message)) {
            good = matches(text, task.words);
        } else if (GroupCrypto.isSafe(text)) {
            final GroupCrypto.Result note = crypto == null || message.fwd_from != null ? null : crypto.receive(task.dialogId, task.dialogId, message.id, false, text, 0);
            final String opened = note == null || note.kind != GroupCrypto.Kind.TEXT ? null : note.file != null ? caption(note.file) : note.text;
            good = opened != null && matches(opened, task.words);
        } else {
            good = task.hits.containsKey(GroupCrypto.textName(text));
        }
        if (good && fits(task, message)) {
            task.found.put(message.id, message);
        }
    }

    private static boolean fits(Task task, TLRPC.Message message) {
        if (task.from != 0 && MessageObject.getFromChatId(message) != task.from) {
            return false;
        }
        if (task.topic != 0 && MessageObject.getTopicId(task.account, message, !Groups.isSafe(task.account, task.dialogId)) != task.topic) {
            return false;
        }
        if (task.tag == null) {
            return true;
        }
        if (message.reactions != null) {
            for (TLRPC.ReactionCount one : message.reactions.results) {
                if (task.tag.equals(ReactionsLayoutInBubble.VisibleReaction.fromTL(one.reaction))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addMissing(Task task, int after) {
        if (task.topic == 0 && task.tag == null) {
            final long self = UserConfig.getInstance(task.account).getClientUserId();
            for (Hit hit : task.hits.values()) {
                if (hit.id > after && !task.found.containsKey(hit.id)) {
                    final TLRPC.TL_message message = new TLRPC.TL_message();
                    message.id = hit.id;
                    message.out = hit.from == self;
                    message.from_id = new TLRPC.TL_peerUser();
                    message.from_id.user_id = hit.from;
                    message.flags = 256;
                    message.dialog_id = task.dialogId;
                    message.peer_id = MessagesController.getInstance(task.account).getPeer(task.dialogId);
                    message.media = new TLRPC.TL_messageMediaEmpty();
                    message.message = hit.text;
                    task.found.put(hit.id, message);
                }
            }
        }
    }

    private static void finish(Task task, int after) {
        addMissing(task, after);
        final ArrayList<MessageObject> result = new ArrayList<>();
        final boolean safe = Groups.isSafe(task.account, task.dialogId), tagged = task.query.trim().startsWith("#") || task.query.trim().startsWith("$");
        for (TLRPC.Message message : task.found.values()) {
            if (result.size() == MOST) {
                break;
            }
            try {
                final MessageObject object = new MessageObject(task.account, message, null, null, null, null, null, true, true, 0, false, false, safe);
                object.isPrimaryGroupMessage = object.hasValidGroupId();
                object.setQuery(task.query, !tagged);
                result.add(object);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (task.callback.wanted()) {
                task.callback.done(result);
            }
        });
    }
}
