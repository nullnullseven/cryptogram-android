package org.cryptogram;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;

/**
 * Everything Cryptogram writes on the screen, in the language chosen in Telegram: assets/cryptogram/(language).txt.
 * What has no translation is shown in English. Telegram's own words (Cancel, Done and so on) are taken from Telegram.
 */
public final class Lang {

    private static final HashMap<String, HashMap<String, String>> files = new HashMap<>();

    private Lang() {}

    /** The text with this name; {0}, {1} in it are replaced with the arguments. */
    public static String t(String name, Object... args) {
        String text = null;
        for (String language : languages()) {
            text = file(language).get(name);
            if (text != null) {
                break;
            }
        }
        return text == null ? name : fill(text, args);
    }

    /** In one pass, so that a name with braces inside cannot break anything. */
    static String fill(String text, Object... args) {
        final StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            final int n = i + 2 < text.length() && text.charAt(i) == '{' && text.charAt(i + 2) == '}' ? text.charAt(i + 1) - '0' : -1;
            if (n >= 0 && n < args.length) {
                out.append(args[n]);
                i += 2;
            } else {
                out.append(text.charAt(i));
            }
        }
        return out.toString();
    }

    /** From the exact one to English. A language made by users names the one it is based on. */
    private static String[] languages() {
        try {
            final LocaleController.LocaleInfo info = LocaleController.getInstance().getCurrentLocaleInfo();
            if (info != null) {
                return new String[]{code(info.shortName), code(info.baseLangCode), code(info.pluralLangCode), "en"};
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return new String[]{"en"};
    }

    /** "pt_br", "pt-BR" and "pt" are one file: only the language matters. */
    static String code(String language) {
        return language == null ? "" : language.toLowerCase(Locale.ROOT).split("[_-]", 2)[0];
    }

    private static HashMap<String, String> file(String language) {
        synchronized (files) {
            HashMap<String, String> known = files.get(language);
            if (known == null) {
                known = new HashMap<>();
                if (language.matches("[a-z]{2,3}")) {
                    try (InputStream in = ApplicationLoader.applicationContext.getAssets().open("cryptogram/" + language + ".txt")) {
                        known = read(in);
                    } catch (java.io.FileNotFoundException e) {
                        // there is no such translation
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
                files.put(language, known);
            }
            return known;
        }
    }

    static HashMap<String, String> read(InputStream in) throws java.io.IOException {
        final HashMap<String, String> result = new HashMap<>();
        final BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        for (String line; (line = reader.readLine()) != null; ) {
            final int equals = line.indexOf('=');
            if (equals > 0 && line.charAt(0) != '#') {
                result.put(line.substring(0, equals).trim(), line.substring(equals + 1).replace("\\n", "\n"));
            }
        }
        return result;
    }
}
