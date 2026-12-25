package org.cryptogram;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.List;

/**
 * Forwarding into a chat with a closed lock. Telegram's own forwarding is a request to the server ("copy message 5 of
 * channel X there"), so it can never be encrypted. Instead the content is taken on this phone, encrypted, and sent as
 * a new message. The name of the source travels inside the encrypted text.
 */
final class Reposts {

    static final String MARK = "↪ ";
    private static final int MAX_NAME = 64;

    private Reposts() {}

    private static final class Refused extends Exception {
        Refused(String why) { super(why); }
    }

    /** Everything is checked before anything is sent: a half of the selected messages would be worse than a refusal. */
    static void send(int account, ArrayList<MessageObject> messages, long peer, boolean hideSender, boolean hideCaption, boolean notify,
                     MessageObject topic, long payStars) {
        List<SendMessagesHelper.SendMessageParams> list = new ArrayList<>();
        try {
            long group = 0;
            String lastLabel = null;
            for (MessageObject m : messages) {
                if (m == null || m.messageOwner == null) {
                    throw new Refused("сообщение не найдено");
                }
                boolean ownNote = Groups.isSafe(account, peer) && Groups.isSafe(account, m.getDialogId()) && m.messageOwner.fwd_from == null;
                String label = hideSender || ownNote ? null : source(account, m);
                long id = m.messageOwner.grouped_id;
                boolean sameAlbum = id != 0 && id == group && TextUtils.equals(label, lastLabel);
                group = id;
                lastLabel = label;
                add(account, list, m, peer, sameAlbum ? null : label, hideCaption, notify, topic);
            }
        } catch (Refused e) {
            Groups.toast("Репост не отправлен: " + e.getMessage());
            return;
        } catch (Throwable e) {
            FileLog.e(e);
            Groups.toast("Репост не отправлен: не удалось прочитать сообщение");
            return;
        }
        for (SendMessagesHelper.SendMessageParams p : list) {
            p.payStars = payStars;
            if (p.photo != null || p.document != null) {
                Groups.toast("Готовлю и шифрую репост, он появится в чате чуть позже");
                break;
            }
        }
        AndroidUtilities.runOnUIThread(() -> next(account, list, 0, 0, null));
    }

    /** Strictly one after another: a text must not overtake the picture that stood before it. */
    private static void next(int account, List<SendMessagesHelper.SendMessageParams> list, int index, int failed, String lastError) {
        if (index >= list.size()) {
            if (failed > 0) {
                Groups.toast("Не удалось переслать вложений: " + failed + ". " + lastError);
            }
            return;
        }
        SendMessagesHelper.SendMessageParams p = list.get(index);
        if (p.photo == null && p.document == null) {
            Groups.encryptAndSend(account, new Groups.Outgoing(p, null));
            next(account, list, index + 1, failed, lastError);
            return;
        }
        Media.prepare(account, p, (ready, error) -> {
            if (error == null) {
                Groups.encryptAndSend(account, new Groups.Outgoing(p, ready));
            }
            next(account, list, index + 1, error == null ? failed : failed + 1, error == null ? lastError : error);
        });
    }

    private static void add(int account, List<SendMessagesHelper.SendMessageParams> list, MessageObject m, long peer, String label,
                            boolean hideCaption, boolean notify, MessageObject topic) throws Refused {
        TLRPC.Message message = m.messageOwner;
        if (!m.canForwardMessage() || MessagesController.getInstance(account).isPeerNoForwards(m.getDialogId())) {
            throw new Refused("автор запретил пересылку");
        }
        if (message.action != null || m.getId() <= 0) {
            throw new Refused("это служебное или ещё не отправленное сообщение");
        }
        String text;
        if (Groups.isOurs(message)) {
            text = Groups.openedText(account, message);
            if (text == null) {
                throw new Refused("зашифрованное сообщение сначала нужно открыть (закройте замок в том чате)");
            }
            if (text.startsWith(MARK)) {
                label = null; // already names the first source
            }
        } else {
            text = withLinks(message.message == null ? "" : message.message, message.entities);
        }

        TLRPC.MessageMedia media = message.media;
        boolean plain = media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage;
        boolean photo = media instanceof TLRPC.TL_messageMediaPhoto && media.photo instanceof TLRPC.TL_photo;
        boolean document = media instanceof TLRPC.TL_messageMediaDocument && media.document instanceof TLRPC.TL_document;
        if (message.rich_message != null || !plain && !photo && !document || plain && text.trim().isEmpty()) {
            throw new Refused("такой вид сообщений (опрос, место, контакт, история, статья и подобные) зашифровать нельзя");
        }
        if (!plain && (media.ttl_seconds != 0 || m.isVoiceOnce() || m.isRoundOnce())) {
            throw new Refused("одноразовое сообщение пересылать нельзя");
        }
        if (document && media.document.size > FileCrypto.MAX_SIZE) {
            throw new Refused("файл больше 1,9 ГБ");
        }
        if (plain) {
            list.add(text(label == null ? text : label + "\n" + text, peer, notify, topic));
            return;
        }
        if (hideCaption) {
            text = "";
        }
        if (label != null) {
            if (m.isRoundVideo()) {
                // nothing is ever written under a round video
                list.add(text(label, peer, notify, topic));
            } else if (!m.isAnyKindOfSticker()) {
                text = text.isEmpty() ? label : label + "\n" + text;
            }
        }
        // The parent object is needed to download the file, and it also tells Media.prepare that the file is not ours to delete.
        // The path stays empty: it could lead to the original in the gallery.
        SendMessagesHelper.SendMessageParams p = photo
                ? SendMessagesHelper.SendMessageParams.of((TLRPC.TL_photo) media.photo, null, peer, null, topic, text, null, null, null, notify, 0, 0, 0, m, false, media.spoiler)
                : SendMessagesHelper.SendMessageParams.of((TLRPC.TL_document) media.document, null, null, peer, null, topic, text, null, null, null, notify, 0, 0, 0, m, null, false, media.spoiler);
        list.add(p);
    }

    private static SendMessagesHelper.SendMessageParams text(String text, long peer, boolean notify, MessageObject topic) {
        return SendMessagesHelper.SendMessageParams.of(text, peer, null, topic, null, false, null, null, null, notify, 0, 0, null, false);
    }

    /** The same name that Telegram writes after "Forwarded from". */
    private static String source(int account, MessageObject m) {
        TLRPC.Message message = m.messageOwner;
        String name = null;
        if (message.fwd_from != null) {
            name = m.getForwardedName();
            if (name == null) {
                name = message.fwd_from.from_name;
            }
        } else {
            long id = MessageObject.getPeerId(message.from_id);
            if (id == 0) {
                id = message.out && !message.post ? UserConfig.getInstance(account).getClientUserId() : m.getDialogId();
            }
            MessagesController controller = MessagesController.getInstance(account);
            if (id > 0) {
                TLRPC.User user = controller.getUser(id);
                name = user == null ? null : UserObject.getUserName(user);
            } else {
                TLRPC.Chat chat = controller.getChat(-id);
                name = chat == null ? null : chat.title;
            }
        }
        return label(name);
    }

    static String label(String name) {
        name = name == null ? "" : name.replaceAll("\\s+", " ").trim();
        if (name.codePointCount(0, name.length()) > MAX_NAME) {
            name = name.substring(0, name.offsetByCodePoints(0, MAX_NAME)) + "…";
        }
        return MARK + (name.isEmpty() ? "Репост" : name);
    }

    /** Only the letters are encrypted, so an address hidden behind a word is written out, otherwise it would be lost. */
    static String withLinks(String text, List<TLRPC.MessageEntity> entities) {
        if (entities == null || entities.isEmpty()) {
            return text;
        }
        List<TLRPC.MessageEntity> links = new ArrayList<>();
        for (TLRPC.MessageEntity e : entities) {
            if (e instanceof TLRPC.TL_messageEntityTextUrl && !TextUtils.isEmpty(e.url) && e.offset >= 0 && e.length > 0 && e.length <= text.length() - e.offset) {
                links.add(e);
            }
        }
        // from the end, so that the earlier positions stay right
        java.util.Collections.sort(links, (a, b) -> Integer.compare(b.offset + b.length, a.offset + a.length));
        StringBuilder out = new StringBuilder(text);
        for (TLRPC.MessageEntity e : links) {
            int end = e.offset + e.length;
            String word = text.substring(e.offset, end);
            if (word.trim().isEmpty() || word.contains(e.url)) {
                continue; // an invisible link only makes a preview
            }
            while (Character.isWhitespace(text.charAt(end - 1))) {
                end--;
            }
            out.insert(end, " (" + e.url + ")");
        }
        return out.toString();
    }
}
