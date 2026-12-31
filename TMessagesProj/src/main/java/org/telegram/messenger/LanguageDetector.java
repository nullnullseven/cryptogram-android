package org.telegram.messenger;

import android.content.Context;
import android.os.Build;
import android.view.textclassifier.TextClassificationManager;
import android.view.textclassifier.TextLanguage;

public class LanguageDetector {
    public interface StringCallback {
        void run(String str);
    }
    public interface ExceptionCallback {
        void run(Exception e);
    }

    public static boolean hasSupport() {
        return Build.VERSION.SDK_INT >= 29;
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail) {
        detectLanguage(text, onSuccess, onFail, false);
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail, boolean initializeFirst) {
        Utilities.globalQueue.postRunnable(() -> {
            final String language = detect(text);
            AndroidUtilities.runOnUIThread(() -> {
                if (language != null) {
                    if (onSuccess != null) {
                        onSuccess.run(language);
                    }
                } else if (onFail != null) {
                    onFail.run(new Exception("no language detector"));
                }
            });
        });
    }

    private static String detect(String text) {
        if (!hasSupport() || org.cryptogram.Groups.privateChatOpen()) {
            return null;
        }
        try {
            final TextLanguage result = ((TextClassificationManager) ApplicationLoader.applicationContext.getSystemService(Context.TEXT_CLASSIFICATION_SERVICE))
                    .getTextClassifier().detectLanguage(new TextLanguage.Request.Builder(text).build());
            if (result.getLocaleHypothesisCount() > 0 && result.getConfidenceScore(result.getLocale(0)) >= 0.5f) {
                return result.getLocale(0).getLanguage();
            }
            return "und";
        } catch (Throwable e) {
            FileLog.e(e, false);
            return null;
        }
    }
}
