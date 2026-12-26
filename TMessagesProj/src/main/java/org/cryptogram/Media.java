package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.VideoEditedInfo;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.OutputSerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Encrypted files in groups. For Telegram it is always a nameless document with letters and digits under it.
 * On the screen the message is replaced by a copy (Shown) that looks like a photo, a voice message and so on;
 * the copy writes the ORIGINAL when it is saved or sent, so neither keys nor names get into Telegram's database.
 */
public final class Media {

    private static final String OUT_NAME = "cryptogram.bin";
    private static final byte TINY = 0x43;
    private static final String TGS = "application/x-tgsticker";
    private static final int PHOTO_ID = 77, THUMB_ID = 78;
    private static final long KEEP_BYTES = 2L * 1024 * 1024 * 1024;

    private static final DispatchQueue queue = new DispatchQueue("cryptogramFiles");
    private static final Set<Long> broken = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile boolean cleaned;

    private Media() {}

    // ---- what is shown ----

    /** The document as it looks after decryption. Its size is the size of what has to be downloaded. */
    public static final class Doc extends TLRPC.TL_document {
        FileCrypto.Info info;
        File file;
        TLRPC.Document original;

        @Override
        public void serializeToStream(OutputSerializedData stream) {
            original.serializeToStream(stream);
        }
    }

    private static final class PhotoMedia extends TLRPC.TL_messageMediaPhoto {
        TLRPC.MessageMedia original;

        @Override
        public void serializeToStream(OutputSerializedData stream) {
            original.serializeToStream(stream);
        }
    }

    /** The place of a picture; the picture itself is the file of the document. */
    private static final class Place extends TLRPC.TL_fileLocationToBeDeprecated {
        Doc doc;
        boolean thumb;
    }

    public static final class Shown extends TLRPC.TL_message {
        private TLRPC.Message original;

        @Override
        public void serializeToStream(OutputSerializedData stream) {
            restore().serializeToStream(stream);
        }

        /** The message as Telegram knows it, but with everything that has changed since (reactions, views, id). */
        TLRPC.Message restore() {
            TLRPC.TL_message message = new TLRPC.TL_message();
            copy(this, message);
            message.message = original.message;
            message.media = original.media;
            message.entities = original.entities;
            message.attachPath = original.attachPath;
            message.params = original.params;
            return message;
        }
    }

    private static final Field[] FIELDS = fields();

    private static Field[] fields() {
        List<Field> list = new ArrayList<>();
        for (Class<?> c = TLRPC.Message.class; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && !Modifier.isFinal(field.getModifiers())) {
                    field.setAccessible(true);
                    list.add(field);
                }
            }
        }
        return list.toArray(new Field[0]);
    }

    private static void copy(TLRPC.Message from, TLRPC.Message to) {
        try {
            for (Field field : FIELDS) {
                field.set(to, field.get(from));
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Called when a message gets on the screen. Everything that is not an encrypted file is returned as it is. */
    public static TLRPC.Message wrap(int account, TLRPC.Message message) {
        if (message instanceof Shown) {
            return Groups.opens(account, MessageObject.getDialogId(message)) ? message : ((Shown) message).restore();
        }
        if (!isSealed(message) || message.id <= 0 || message.fwd_from != null || message.send_state != MessageObject.MESSAGE_SEND_STATE_SENT) {
            return message;
        }
        try {
            long dialogId = MessageObject.getDialogId(message);
            FileCrypto.Info info = Groups.opens(account, dialogId) ? Groups.fileInfo(account, message) : null;
            TLRPC.Document source = message.media.document;
            if (info == null || source.size != FileCrypto.sealedSize(info.size)) {
                return message;
            }
            Shown shown = new Shown();
            copy(message, shown);
            shown.original = message;
            shown.attachPath = "";
            shown.params = null;
            shown.entities = new ArrayList<>();
            shown.media = media(document(info, source), message.media);
            return shown;
        } catch (Throwable e) {
            FileLog.e(e);
            return message;
        }
    }

    static boolean isSealed(TLRPC.Message message) {
        return Groups.isOurs(message) && GroupCrypto.isMessage(message.message)
                && message.media instanceof TLRPC.TL_messageMediaDocument && message.media.document instanceof TLRPC.TL_document;
    }

    private static Doc document(FileCrypto.Info info, TLRPC.Document source) {
        Doc doc = new Doc();
        doc.info = info;
        doc.original = source;
        doc.file = file(info);
        doc.id = source.id;
        doc.access_hash = source.access_hash;
        doc.file_reference = source.file_reference;
        doc.dc_id = source.dc_id;
        doc.date = source.date;
        doc.size = source.size;
        doc.mime_type = info.mime;
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = info.name;
        switch (info.kind) {
            case FileCrypto.Info.VIDEO:
            case FileCrypto.Info.ROUND:
            case FileCrypto.Info.GIF: {
                doc.mime_type = "video/mp4";
                if (info.kind == FileCrypto.Info.GIF && "image/gif".equals(info.mime)) {
                    doc.mime_type = info.mime;
                    size(doc, info);
                } else {
                    video(doc, info);
                }
                if (info.kind == FileCrypto.Info.GIF) {
                    doc.attributes.add(new TLRPC.TL_documentAttributeAnimated());
                }
                break;
            }
            case FileCrypto.Info.VOICE:
            case FileCrypto.Info.MUSIC: {
                TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
                audio.duration = info.durationMs / 1000.0;
                audio.voice = info.kind == FileCrypto.Info.VOICE;
                if (audio.voice) {
                    doc.mime_type = "audio/ogg";
                    audio.waveform = info.waveform;
                    audio.flags |= 4;
                } else {
                    audio.title = info.title;
                    audio.performer = info.performer;
                    audio.flags |= 3;
                }
                doc.attributes.add(audio);
                break;
            }
            case FileCrypto.Info.STICKER: {
                TLRPC.TL_documentAttributeSticker sticker = new TLRPC.TL_documentAttributeSticker();
                sticker.alt = info.emoji;
                sticker.stickerset = new TLRPC.TL_inputStickerSetEmpty();
                doc.attributes.add(sticker);
                if ("video/webm".equals(info.mime)) {
                    video(doc, info);
                } else {
                    size(doc, info);
                }
                break;
            }
            case FileCrypto.Info.FILE:
                if (info.width > 0 && info.height > 0) {
                    size(doc, info);
                }
                break;
        }
        if (!TextUtils.isEmpty(info.name)) {
            doc.attributes.add(name);
        }
        if (TGS.equals(doc.mime_type)) {
            if (info.kind == FileCrypto.Info.STICKER && info.size <= FileCrypto.MAX_TGS) {
                // Telegram takes a vector sticker without any picture for an ordinary file
                TLRPC.TL_photoSizeEmpty none = new TLRPC.TL_photoSizeEmpty();
                none.type = "s";
                doc.thumbs.add(none);
                doc.flags |= 1;
                return doc;
            }
            doc.mime_type = "application/octet-stream"; // stays a file and is never drawn
        }
        if (info.thumb.length > 0 && info.kind != FileCrypto.Info.PHOTO && info.kind != FileCrypto.Info.STICKER) {
            doc.thumbs.add(tiny(info));
            if (info.kind == FileCrypto.Info.VIDEO) {
                float scale = Math.min(1f, 320f / Math.max(info.width, info.height));
                doc.thumbs.add(place(doc, THUMB_ID, "m", Math.max(1, (int) (info.width * scale)), Math.max(1, (int) (info.height * scale))));
            }
            doc.flags |= 1;
        }
        return doc;
    }

    private static void size(Doc doc, FileCrypto.Info info) {
        TLRPC.TL_documentAttributeImageSize size = new TLRPC.TL_documentAttributeImageSize();
        size.w = info.width;
        size.h = info.height;
        doc.attributes.add(size);
    }

    private static void video(Doc doc, FileCrypto.Info info) {
        TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
        video.w = info.width;
        video.h = info.height;
        video.duration = info.durationMs / 1000.0;
        video.round_message = info.kind == FileCrypto.Info.ROUND;
        video.nosound = info.silent;
        doc.attributes.add(video);
    }

    private static TLRPC.PhotoSize tiny(FileCrypto.Info info) {
        TLRPC.TL_photoStrippedSize size = new TLRPC.TL_photoStrippedSize();
        size.type = "i";
        size.bytes = info.thumb;
        size.w = size.h = 50;
        return size;
    }

    private static TLRPC.PhotoSize place(Doc doc, int id, String type, int w, int h) {
        Place place = new Place();
        place.doc = doc;
        place.thumb = id == THUMB_ID;
        place.dc_id = doc.dc_id;
        place.volume_id = doc.id;
        place.local_id = id;
        TLRPC.TL_photoSize size = new TLRPC.TL_photoSize();
        size.type = type;
        size.w = w;
        size.h = h;
        size.size = (int) Math.min(Integer.MAX_VALUE, doc.size);
        size.location = place;
        return size;
    }

    private static TLRPC.MessageMedia media(Doc doc, TLRPC.MessageMedia original) {
        if (doc.info.kind != FileCrypto.Info.PHOTO) {
            TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
            media.flags |= 1;
            media.document = doc;
            media.spoiler = doc.info.spoiler;
            return media;
        }
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = doc.id;
        photo.dc_id = doc.dc_id;
        photo.date = doc.date;
        photo.access_hash = doc.access_hash;
        photo.file_reference = doc.file_reference;
        if (doc.info.thumb.length > 0) {
            photo.sizes.add(tiny(doc.info));
        }
        photo.sizes.add(place(doc, PHOTO_ID, "y", doc.info.width, doc.info.height));
        PhotoMedia media = new PhotoMedia();
        media.original = original;
        media.flags |= 1;
        media.photo = photo;
        media.spoiler = doc.info.spoiler;
        return media;
    }

    /** A dozen colours instead of Telegram's own tiny JPEG. Null if the bytes are not ours. */
    public static Bitmap tinyBitmap(byte[] bytes) {
        if (bytes.length < 5 || bytes[0] != TINY) {
            return null;
        }
        int w = bytes[1], h = bytes[2];
        if (w <= 0 || h <= 0 || bytes.length != 3 + w * h * 2) {
            return null;
        }
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            int c = (bytes[3 + i * 2] & 0xff) << 8 | bytes[4 + i * 2] & 0xff;
            pixels[i] = 0xff000000 | (c >> 11 & 31) * 255 / 31 << 16 | (c >> 5 & 63) * 255 / 63 << 8 | (c & 31) * 255 / 31;
        }
        return Bitmap.createScaledBitmap(Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888), w * 5, h * 5, true);
    }

    private static byte[] makeTiny(Bitmap picture) {
        float scale = 9f / Math.max(picture.getWidth(), picture.getHeight());
        int w = Math.max(2, Math.round(picture.getWidth() * scale)), h = Math.max(2, Math.round(picture.getHeight() * scale));
        // in two steps, otherwise single random pixels are taken instead of the average colour
        Bitmap small = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(picture, w * 8, h * 8, true), w * 2, h * 2, true);
        small = Bitmap.createScaledBitmap(small, w, h, true);
        byte[] bytes = new byte[3 + w * h * 2];
        bytes[0] = TINY;
        bytes[1] = (byte) w;
        bytes[2] = (byte) h;
        for (int i = 0; i < w * h; i++) {
            int p = small.getPixel(i % w, i / w);
            int c = (p >> 19 & 31) << 11 | (p >> 10 & 63) << 5 | p >> 3 & 31;
            bytes[3 + i * 2] = (byte) (c >> 8);
            bytes[4 + i * 2] = (byte) c;
        }
        return bytes;
    }

    // ---- files on this phone ----

    /** Not in the shared folder of Telegram and not in Android's cloud backup. */
    static File dir(String name) {
        File dir = new File(ApplicationLoader.applicationContext.getNoBackupFilesDir(), "cryptogram/" + name);
        dir.mkdirs();
        return dir;
    }

    private static File file(FileCrypto.Info info) {
        clean();
        return new File(dir("in"), FileCrypto.diskName(info));
    }

    /** The message is deleted, so are the decrypted file and its pictures. */
    static void delete(FileCrypto.Info info) {
        File file = new File(dir("in"), FileCrypto.diskName(info));
        file.delete();
        thumb(file).delete();
        new File(file.getPath() + ".preview").delete();
    }

    private static File thumb(File file) {
        return new File(file.getPath() + ".thumb");
    }

    /** Everything can be downloaded again, so the oldest files may go. */
    private static void clean() {
        if (cleaned) {
            return;
        }
        cleaned = true;
        queue.postRunnable(() -> {
            long now = System.currentTimeMillis(), sum = 0;
            File[] in = dir("in").listFiles(), out = dir("out").listFiles();
            if (in != null) {
                Arrays.sort(in, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (File file : in) {
                    sum += file.length();
                    if (sum > KEEP_BYTES || file.getName().endsWith(".part") && now - file.lastModified() > 3600_000L) {
                        file.delete();
                    }
                }
            }
            if (out != null) {
                for (File file : out) {
                    if (now - file.lastModified() > 14 * 86400_000L) {
                        file.delete();
                    }
                }
            }
        }, 20_000);
    }

    /** The encrypted file behind a document, a picture or its place; null for everything ordinary. */
    public static Doc docOf(Object attach) {
        if (attach instanceof Doc) {
            return (Doc) attach;
        } else if (attach instanceof Place) {
            return ((Place) attach).doc;
        } else if (attach instanceof TLRPC.PhotoSize) {
            return docOf(((TLRPC.PhotoSize) attach).location);
        } else if (attach instanceof ImageLocation) {
            ImageLocation location = (ImageLocation) attach;
            return docOf(location.document != null ? location.document : location.location);
        }
        return null;
    }

    public static File localFile(Object attach) {
        Doc doc = docOf(attach);
        return doc == null ? null : isThumb(attach) ? thumb(doc.file) : doc.file;
    }

    private static boolean isThumb(Object attach) {
        if (attach instanceof TLRPC.PhotoSize) {
            attach = ((TLRPC.PhotoSize) attach).location;
        } else if (attach instanceof ImageLocation) {
            attach = ((ImageLocation) attach).location;
        }
        return attach instanceof Place && ((Place) attach).thumb;
    }

    /** The better preview that Telegram makes from a video must not lie in the shared folder either. */
    public static File previewFile(TLRPC.Document document, File usual) {
        Doc doc = docOf(document);
        return doc == null ? usual : new File(doc.file.getPath() + ".preview");
    }

    /** A preview is made here and never downloaded; a damaged file is not downloaded again and again. */
    public static boolean cannotLoad(Object attach) {
        Doc doc = docOf(attach);
        return doc != null && (isThumb(attach) || broken.contains(doc.id));
    }

    /** After downloading: checks and decrypts. Called on the queue of the file loader. */
    public static boolean open(Doc doc, File downloaded) {
        File part = new File(doc.file.getPath() + "." + Utilities.random.nextInt(1 << 30) + ".part");
        try {
            FileCrypto.open(downloaded, part, doc.info.key, doc.info.size);
            if (TGS.equals(doc.mime_type) && !FileCrypto.isTgs(part)) {
                throw new GeneralSecurityException("bad vector sticker"); // Telegram's server, which checks them, cannot see this one
            }
            if (!part.renameTo(doc.file)) {
                return false;
            }
            if (doc.info.kind == FileCrypto.Info.VIDEO) {
                saveThumb(videoFrame(doc.file), doc.file);
            }
            return true;
        } catch (GeneralSecurityException e) {
            broken.add(doc.id);
            FileLog.e(e);
            return false;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        } finally {
            part.delete();
        }
    }

    private static Bitmap videoFrame(File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getPath());
            return retriever.getFrameAtTime(0);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void saveThumb(Bitmap frame, File video) {
        if (frame == null) {
            return;
        }
        float scale = Math.min(1f, 320f / Math.max(frame.getWidth(), frame.getHeight()));
        try (FileOutputStream out = new FileOutputStream(thumb(video))) {
            Bitmap.createScaledBitmap(frame, Math.max(1, (int) (frame.getWidth() * scale)), Math.max(1, (int) (frame.getHeight() * scale)), true)
                    .compress(Bitmap.CompressFormat.JPEG, 80, out);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- sending ----

    static final class Ready {
        FileCrypto.Info info;
        File sealed;
    }

    interface ReadyCallback {
        /** On the main thread; error is null on success. */
        void done(Ready ready, String error);
    }

    /** Is this the file that we have encrypted ourselves? Only such files may go out while the lock is closed. */
    static boolean isOutgoing(String path) {
        return path != null && new File(path).getParentFile() != null && new File(path).getParentFile().equals(dir("out"));
    }

    static TLRPC.TL_document outgoing(int account, File sealed) {
        return outgoing(account, sealed, OUT_NAME);
    }

    static TLRPC.TL_document outgoing(int account, File sealed, String fileName) {
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.file_reference = new byte[0];
        doc.date = ConnectionsManager.getInstance(account).getCurrentTime();
        doc.size = sealed.length();
        doc.mime_type = "application/octet-stream";
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = fileName;
        doc.attributes.add(name);
        return doc;
    }

    /** Main thread. Gets the finished file (converts a video, downloads a sticker), then encrypts it. */
    static void prepare(int account, SendMessagesHelper.SendMessageParams p, ReadyCallback callback) {
        FileCrypto.Info info = describe(p);
        if (p.videoEditedInfo != null && p.videoEditedInfo.needConvert()) {
            if (TextUtils.isEmpty(p.path)) {
                callback.done(null, t("media.video"));
                return;
            }
            new Converter(account, p.path, p.videoEditedInfo, file -> seal(info, file, true, callback)).start();
            return;
        }
        FileLoader loader = FileLoader.getInstance(account);
        TLObject source = p.document != null ? p.document : FileLoader.getClosestPhotoSizeWithSize(p.photo.sizes, 100_000, false, null, true);
        File found = null;
        if (source != null) {
            // for a photo the path may be the original from the gallery, with the place where it was taken
            for (File file : new File[]{p.photo != null || TextUtils.isEmpty(p.path) ? null : new File(p.path), loader.getPathToAttach(source, false), loader.getPathToAttach(source, true)}) {
                if (file != null && file.isFile() && file.length() > 0) {
                    found = file;
                    break;
                }
            }
        }
        if (found != null) {
            boolean ours = info.kind == FileCrypto.Info.VOICE || info.kind == FileCrypto.Info.ROUND;
            seal(info, found, ours && p.parentObject == null, callback);
        } else if (p.document != null && p.document.id != 0 && p.document.dc_id > 0) {
            new Download(account, FileLoader.getAttachFileName(p.document), file -> seal(info, file, false, callback))
                    .start(() -> loader.loadFile(p.document, p.parentObject, FileLoader.PRIORITY_HIGH, 0));
        } else if (p.photo != null && p.photo.id != 0 && source != null) {
            new Download(account, FileLoader.getAttachFileName(source), file -> seal(info, file, false, callback))
                    .start(() -> loader.loadFile(ImageLocation.getForPhoto((TLRPC.PhotoSize) source, p.photo), p.parentObject, "jpg", FileLoader.PRIORITY_HIGH, 0));
        } else {
            callback.done(null, t("media.notFound"));
        }
    }

    private static FileCrypto.Info describe(SendMessagesHelper.SendMessageParams p) {
        FileCrypto.Info info = new FileCrypto.Info();
        info.spoiler = p.hasMediaSpoilers;
        info.caption = p.caption == null ? "" : p.caption;
        if (p.document == null) {
            info.kind = FileCrypto.Info.PHOTO;
            info.mime = "image/jpeg";
            return info;
        }
        info.mime = p.document.mime_type == null ? "" : p.document.mime_type;
        info.name = FileLoader.getDocumentFileName(p.document);
        boolean sticker = false, animated = "image/gif".equals(info.mime), video = false, round = false;
        for (TLRPC.DocumentAttribute a : p.document.attributes) {
            if (a instanceof TLRPC.TL_documentAttributeSticker) {
                sticker = true;
                info.emoji = a.alt == null ? "" : a.alt;
            } else if (a instanceof TLRPC.TL_documentAttributeAnimated) {
                animated = true;
            } else if (a instanceof TLRPC.TL_documentAttributeImageSize) {
                info.width = a.w;
                info.height = a.h;
            } else if (a instanceof TLRPC.TL_documentAttributeVideo) {
                video = true;
                round = a.round_message;
                info.silent = a.nosound;
                info.width = a.w;
                info.height = a.h;
                info.durationMs = (int) Math.max(0, a.duration * 1000);
            } else if (a instanceof TLRPC.TL_documentAttributeAudio) {
                info.kind = a.voice ? FileCrypto.Info.VOICE : FileCrypto.Info.MUSIC;
                info.durationMs = (int) Math.max(0, a.duration * 1000);
                info.title = a.title;
                info.performer = a.performer;
                info.waveform = a.waveform == null || a.waveform.length > 100 ? new byte[0] : a.waveform;
            }
        }
        if (sticker) {
            info.kind = FileCrypto.Info.STICKER;
            info.name = TGS.equals(info.mime) ? "sticker.tgs" : "video/webm".equals(info.mime) ? "sticker.webm" : "sticker.webp";
        } else if (round) {
            info.kind = FileCrypto.Info.ROUND;
        } else if (animated) {
            info.kind = FileCrypto.Info.GIF;
        } else if (video) {
            info.kind = FileCrypto.Info.VIDEO;
        }
        return info;
    }

    private static void seal(FileCrypto.Info info, File source, boolean deleteSource, ReadyCallback callback) {
        if (source == null) {
            callback.done(null, t("media.file"));
            return;
        }
        queue.postRunnable(() -> {
            Ready ready = new Ready();
            String error = null;
            File sealed = null;
            try {
                info.size = source.length();
                if (info.size <= 0 || info.size > FileCrypto.MAX_SIZE) {
                    throw new IllegalArgumentException("size");
                }
                Bitmap picture = null;
                if (info.kind == FileCrypto.Info.PHOTO) {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(source.getPath(), options);
                    info.width = options.outWidth;
                    info.height = options.outHeight;
                    options.inJustDecodeBounds = false;
                    options.inSampleSize = Math.max(1, Math.max(info.width, info.height) / 160);
                    picture = BitmapFactory.decodeFile(source.getPath(), options);
                } else if (info.kind == FileCrypto.Info.VIDEO || info.kind == FileCrypto.Info.ROUND || info.kind == FileCrypto.Info.GIF && !"image/gif".equals(info.mime)) {
                    picture = videoFrame(source);
                }
                if (picture != null) {
                    info.thumb = makeTiny(picture);
                    if (info.kind != FileCrypto.Info.PHOTO && (info.width <= 0 || info.height <= 0)) {
                        info.width = picture.getWidth();
                        info.height = picture.getHeight();
                    }
                }
                if (info.kind == FileCrypto.Info.STICKER && (info.width <= 0 || info.height <= 0)) {
                    info.width = info.height = 512;
                } else if (info.kind != FileCrypto.Info.FILE && info.kind != FileCrypto.Info.VOICE && info.kind != FileCrypto.Info.MUSIC && (info.width <= 0 || info.height <= 0)) {
                    // cannot be shown as a picture, but can be sent as a file
                    info.kind = FileCrypto.Info.FILE;
                    info.width = info.height = 0;
                }
                new java.security.SecureRandom().nextBytes(info.key);
                sealed = new File(dir("out"), Base62.encode(GroupCrypto.sha(info.key)) + ".bin");
                FileCrypto.seal(source, sealed, info.key, info.size);
                if (info.size < 100 * 1024 * 1024) {
                    // the sender sees the file at once, without downloading it back
                    File mine = file(info), part = new File(mine.getPath() + ".part");
                    if (AndroidUtilities.copyFile(source, part) && part.renameTo(mine) && info.kind == FileCrypto.Info.VIDEO) {
                        saveThumb(picture, mine);
                    }
                }
                ready.info = info;
                ready.sealed = sealed;
            } catch (IllegalArgumentException e) {
                error = t("media.size");
            } catch (Throwable e) {
                FileLog.e(e);
                error = t("media.encrypt");
                if (sealed != null) {
                    sealed.delete();
                }
            }
            if (deleteSource && error == null) {
                source.delete();
            }
            String problem = error;
            AndroidUtilities.runOnUIThread(() -> callback.done(problem == null ? ready : null, problem));
        });
    }

    interface FileCallback {
        void done(File file);
    }

    private static final class Converter implements NotificationCenter.NotificationCenterDelegate {
        private final NotificationCenter center;
        private final MessageObject message;
        private final FileCallback callback;

        Converter(int account, String path, VideoEditedInfo info, FileCallback callback) {
            TLRPC.TL_message m = new TLRPC.TL_message();
            m.id = 1;
            m.attachPath = path;
            center = NotificationCenter.getInstance(account);
            message = new MessageObject(account, m, (MessageObject) null, false, false);
            message.videoEditedInfo = info;
            this.callback = callback;
        }

        void start() {
            center.addObserver(this, NotificationCenter.filePreparingFailed);
            center.addObserver(this, NotificationCenter.fileNewChunkAvailable);
            if (!MediaController.getInstance().scheduleVideoConvert(message, false, false, false)) {
                finish(null);
            }
        }

        private void finish(File file) {
            center.removeObserver(this, NotificationCenter.filePreparingFailed);
            center.removeObserver(this, NotificationCenter.fileNewChunkAvailable);
            callback.done(file);
        }

        @Override
        public void didReceivedNotification(int id, int account, Object... args) {
            if (args[0] != message) {
                return;
            }
            if (id == NotificationCenter.filePreparingFailed) {
                finish(null);
            } else if ((Long) args[3] > 0) {
                finish(new File((String) args[1]));
            }
        }
    }

    static final class Download implements NotificationCenter.NotificationCenterDelegate {
        private final NotificationCenter center;
        private final String name;
        private final FileCallback callback;
        private final Runnable timeout = () -> finish(null);

        Download(int account, String name, FileCallback callback) {
            center = NotificationCenter.getInstance(account);
            this.name = name;
            this.callback = callback;
        }

        void start(Runnable load) {
            center.addObserver(this, NotificationCenter.fileLoaded);
            center.addObserver(this, NotificationCenter.fileLoadFailed);
            center.addObserver(this, NotificationCenter.fileLoadProgressChanged);
            AndroidUtilities.runOnUIThread(timeout, 120_000);
            load.run();
        }

        private void finish(File file) {
            AndroidUtilities.cancelRunOnUIThread(timeout);
            center.removeObserver(this, NotificationCenter.fileLoaded);
            center.removeObserver(this, NotificationCenter.fileLoadFailed);
            center.removeObserver(this, NotificationCenter.fileLoadProgressChanged);
            callback.done(file);
        }

        @Override
        public void didReceivedNotification(int id, int account, Object... args) {
            if (!name.equals(args[0])) {
                return;
            }
            if (id == NotificationCenter.fileLoadProgressChanged) {
                // a big file may take long; only silence means that something is wrong
                AndroidUtilities.cancelRunOnUIThread(timeout);
                AndroidUtilities.runOnUIThread(timeout, 120_000);
            } else {
                finish(id == NotificationCenter.fileLoaded ? (File) args[1] : null);
            }
        }
    }

    // ---- after sending: the nameless file turns into a photo, a voice message... ----

    private static final Set<Integer> watched = Collections.newSetFromMap(new ConcurrentHashMap<>());

    /** Main thread. */
    static void watchSent(int account) {
        if (!watched.add(account)) {
            return;
        }
        NotificationCenter.getInstance(account).addObserver((id, a, args) -> {
            if (!(args[2] instanceof TLRPC.Message) || !isSealed((TLRPC.Message) args[2])) {
                return;
            }
            TLRPC.Message message = (TLRPC.Message) args[2];
            if (isOutgoing(message.attachPath)) {
                new File(message.attachPath).delete();
            }
            AndroidUtilities.runOnUIThread(() -> {
                ArrayList<MessageObject> list = new ArrayList<>();
                list.add(new MessageObject(account, message, true, true));
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.replaceMessagesObjects, MessageObject.getDialogId(message), list);
                Groups.refreshPreview(account, MessageObject.getDialogId(message));
            }, 400);
        }, NotificationCenter.messageReceivedByServer);
    }
}
