package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.IBinder;
import android.view.textclassifier.TextClassificationManager;
import android.view.textclassifier.TextLanguage;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_feed;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.davidv.translator.ErrorType;
import dev.davidv.translator.ITranslationCallback;
import dev.davidv.translator.ITranslationService;
import dev.davidv.translator.TranslationError;

public final class Offline {

    private Offline() {}

    private static final String APP = "dev.davidv.translator";
    private static final String SIGNER = "2b3806e745d809018a51be58d0635ffc74cc9733439407ab1ed0424a4db3e1fb";
    private static final int OLDEST = 342;
    private static final long PATIENCE = 60_000, IDLE = 60_000;
    private static final Pattern KEEP = Pattern.compile("(?:https?://|www\\.|tg://)\\S+|(?<![\\w.])[@#][\\w]+");

    private static final String LANGUAGES = " af ar az be bg bn bs ca cs da de el en es et eu fa fi fr gl gu he hi hr hu id is it ja ka kn"
            + " ko lt lv ml mr ms nb nl nn no pl pt ro ru sk sl sq sr sv sw ta te th tl tr ug uk ur vi zh zh_hant ";

    private static final class Job {
        final String text, from, to;
        final Utilities.Callback<String> done;
        boolean over;

        Job(String text, String from, String to, Utilities.Callback<String> done) {
            this.text = text;
            this.from = from;
            this.to = to;
            this.done = done;
        }
    }

    private static final ArrayList<Job> jobs = new ArrayList<>();
    private static ITranslationService service;
    private static ServiceConnection connection;
    private static final Runnable rest = Offline::release;

    public static boolean on() {
        return Extras.translatesOffline();
    }

    public static boolean ready() {
        try {
            final PackageManager manager = ApplicationLoader.applicationContext.getPackageManager();
            final Signature[] signers;
            final PackageInfo info;
            if (Build.VERSION.SDK_INT >= 28) {
                info = manager.getPackageInfo(APP, PackageManager.GET_SIGNING_CERTIFICATES);
                signers = info.signingInfo.getApkContentsSigners();
            } else {
                info = manager.getPackageInfo(APP, PackageManager.GET_SIGNATURES);
                signers = info.signatures;
            }
            return info.applicationInfo.enabled && info.versionCode >= OLDEST && signers.length == 1
                    && SIGNER.equals(Utilities.bytesToHex(MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray())).toLowerCase(java.util.Locale.ROOT));
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    public static void offer(Context context, Runnable changed) {
        if (context == null || Duress.isActive()) {
            return;
        }
        new AlertDialog.Builder(context)
                .setTitle(t("offline.title"))
                .setMessage(t("offline.need"))
                .setPositiveButton(t("offline.get"), (dialog, which) -> Browser.openUrl(context, "https://f-droid.org/packages/" + APP + "/"))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setNeutralButton(t("offline.cloud"), (dialog, which) -> warn(context, changed))
                .show();
    }

    public static void warn(Context context, Runnable changed) {
        new AlertDialog.Builder(context)
                .setTitle(t("offline.cloud"))
                .setMessage(t("offline.warn"))
                .setPositiveButton(t("offline.cloud"), (dialog, which) -> {
                    Extras.setTranslatesOffline(false);
                    if (changed != null) {
                        changed.run();
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .show();
    }

    public static boolean refuses(Runnable close) {
        if (Groups.refuseServer() || Groups.privateChatOpen()) {
            AndroidUtilities.runOnUIThread(close);
            return true;
        }
        if (on() && !ready()) {
            AndroidUtilities.runOnUIThread(() -> {
                close.run();
                offer(LaunchActivity.instance, null);
            });
            return true;
        }
        return false;
    }

    public static boolean takes(int account, TLObject request, RequestDelegate done) {
        if (request instanceof TLRPC.TL_messages_composeMessageWithAI && ((TLRPC.TL_messages_composeMessageWithAI) request).translate_to_lang != null
                || request instanceof TLRPC.TL_messages_composeRichMessageWithAI && ((TLRPC.TL_messages_composeRichMessageWithAI) request).translate_to_lang != null) {
            if (!on()) {
                return false;
            }
            Groups.toast(t("offline.ai"));
            answer(done, null);
            return true;
        }
        final boolean text = request instanceof TLRPC.TL_messages_translateText;
        if (!text && !(request instanceof TLRPC.TL_messages_translateRichMessage) && !(request instanceof TL_feed.TL_feed_translatePosts)) {
            return false;
        }
        final TLRPC.InputPeer peer = text ? ((TLRPC.TL_messages_translateText) request).peer
                : request instanceof TLRPC.TL_messages_translateRichMessage ? ((TLRPC.TL_messages_translateRichMessage) request).peer : null;
        if (Groups.privateChatOpen() || peer != null && Groups.isPrivate(account, DialogObject.getPeerDialogId(peer))) {
            answer(done, null);
            return true;
        }
        if (!on()) {
            return false;
        }
        if (!text || ((TLRPC.TL_messages_translateText) request).text.isEmpty()) {
            answer(done, null);
            return true;
        }
        final TLRPC.TL_messages_translateText all = (TLRPC.TL_messages_translateText) request;
        next(new ArrayList<>(all.text), all.to_lang, new TLRPC.TL_messages_translateResult(), done);
        return true;
    }

    private static void next(ArrayList<TLRPC.TL_textWithEntities> texts, String to, TLRPC.TL_messages_translateResult result, RequestDelegate done) {
        if (result.result.size() == texts.size()) {
            answer(done, result);
            return;
        }
        translate(texts.get(result.result.size()).text, null, to, translated -> {
            if (translated == null) {
                answer(done, null);
                return;
            }
            final TLRPC.TL_textWithEntities one = new TLRPC.TL_textWithEntities();
            one.text = translated;
            result.result.add(one);
            next(texts, to, result, done);
        });
    }

    private static void answer(RequestDelegate done, TLRPC.TL_messages_translateResult result) {
        if (done == null) {
            return;
        }
        Utilities.stageQueue.postRunnable(() -> {
            TLRPC.TL_error error = null;
            if (result == null) {
                error = new TLRPC.TL_error();
                error.code = 400;
                error.text = "REFUSED_ON_PHONE";
            }
            done.run(result, error);
        });
    }

    public static void translate(String text, String from, String to, Utilities.Callback<String> done) {
        AndroidUtilities.runOnUIThread(() -> {
            if (text == null || text.trim().isEmpty()) {
                done.run(text);
                return;
            }
            if (!on() || to == null || !known(code(to)) || Groups.privateChatOpen() || !ready()) {
                done.run(null);
                return;
            }
            if (from != null && known(code(from))) {
                add(new Job(text, code(from), code(to), done));
                return;
            }
            Utilities.globalQueue.postRunnable(() -> {
                final String guess = guess(text);
                AndroidUtilities.runOnUIThread(() -> {
                    if (guess == null || !on()) {
                        done.run(null);
                    } else {
                        add(new Job(text, guess, code(to), done));
                    }
                });
            });
        });
    }

    private static String guess(String text) {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        try {
            final TextLanguage result = ((TextClassificationManager) ApplicationLoader.applicationContext.getSystemService(Context.TEXT_CLASSIFICATION_SERVICE))
                    .getTextClassifier().detectLanguage(new TextLanguage.Request.Builder(text).build());
            for (int i = 0; i < result.getLocaleHypothesisCount(); i++) {
                final String code = code(result.getLocale(i).toLanguageTag());
                if (known(code)) {
                    return code;
                }
            }
        } catch (Throwable e) {
            FileLog.e(e, false);
        }
        return null;
    }

    static boolean known(String code) {
        return code.matches("[a-z_]+") && LANGUAGES.contains(" " + code + " ");
    }

    private static void add(Job job) {
        jobs.add(job);
        AndroidUtilities.cancelRunOnUIThread(rest);
        AndroidUtilities.runOnUIThread(() -> finish(job, null), PATIENCE);
        if (service != null) {
            send(job);
        } else if (connection == null) {
            bind();
        }
    }

    static String code(String language) {
        final String code = language.toLowerCase(java.util.Locale.ROOT).replace('-', '_');
        if (code.startsWith("zh_hant") || code.equals("zh_tw") || code.equals("zh_hk")) {
            return "zh_hant";
        }
        final int end = code.indexOf('_');
        final String base = end < 0 ? code : code.substring(0, end);
        return base.equals("iw") ? "he" : base.equals("in") ? "id" : base;
    }

    private static void bind() {
        final ServiceConnection mine = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                if (connection != this) {
                    return;
                }
                if (!ready()) {
                    lost(this);
                    return;
                }
                service = ITranslationService.Stub.asInterface(binder);
                for (Job job : new ArrayList<>(jobs)) {
                    send(job);
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                lost(this);
            }

            @Override
            public void onBindingDied(ComponentName name) {
                lost(this);
            }

            @Override
            public void onNullBinding(ComponentName name) {
                lost(this);
            }
        };
        connection = mine;
        boolean bound = false;
        try {
            bound = ApplicationLoader.applicationContext.bindService(new Intent("dev.davidv.translator.ITranslationService").setPackage(APP), mine, Context.BIND_AUTO_CREATE);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (!bound) {
            lost(mine);
        }
    }

    private static void lost(ServiceConnection which) {
        if (connection == which) {
            release();
            for (Job job : new ArrayList<>(jobs)) {
                finish(job, null);
            }
        }
    }

    private static void release() {
        if (connection != null) {
            try {
                ApplicationLoader.applicationContext.unbindService(connection);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        connection = null;
        service = null;
    }

    private static void finish(Job job, String translated) {
        if (job.over) {
            return;
        }
        job.over = true;
        jobs.remove(job);
        if (jobs.isEmpty()) {
            AndroidUtilities.cancelRunOnUIThread(rest);
            AndroidUtilities.runOnUIThread(rest, IDLE);
        }
        job.done.run(translated);
    }

    private static void send(Job job) {
        final ITranslationService to = service;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                to.translateHtml(wrap(job.text), job.from, job.to, new ITranslationCallback.Stub() {
                    @Override
                    public void onTranslationResult(String translated) {
                        final String text = translated == null ? null : unwrap(translated);
                        AndroidUtilities.runOnUIThread(() -> finish(job, text == null || text.isEmpty() ? null : text));
                    }

                    @Override
                    public void onTranslationError(TranslationError error) {
                        final byte type = error == null ? ErrorType.UNEXPECTED : error.type;
                        AndroidUtilities.runOnUIThread(() -> failed(job, type));
                    }
                });
            } catch (Throwable e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(() -> finish(job, null));
            }
        });
    }

    private static void failed(Job job, byte type) {
        if (job.over) {
            return;
        }
        if (type != ErrorType.COULD_NOT_DETECT_LANGUAGE) {
            Groups.toast(t("offline.language"));
        }
        finish(job, null);
    }

    static String wrap(String text) {
        final StringBuilder out = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            out.append("<p>");
            final Matcher keep = KEEP.matcher(line);
            int at = 0;
            while (keep.find()) {
                out.append(escape(line.substring(at, keep.start()))).append("<span translate=\"no\">").append(escape(keep.group())).append("</span>");
                at = keep.end();
            }
            out.append(escape(line.substring(at))).append("</p>");
        }
        return out.toString();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String unwrap(String html) {
        String text = html.replaceAll("(?i)</p>\\s*<p[^>]*>", "\n")
                .replaceAll("(?<=[\\p{L}\\p{N}])(?=<span)", " ").replaceAll("(?<=</span>)(?=[\\p{L}\\p{N}])", " ").replaceAll("<[^>]*>", "");
        text = text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ");
        return text.replace("&amp;", "&").trim();
    }
}
