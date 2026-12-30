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

public final class Lang {

    private static final HashMap<String, HashMap<String, String>> files = new HashMap<>();

    private Lang() {}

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

    private static String[] languages() {
        if (Gate.isClosed()) {
            final String chosen = ApplicationLoader.applicationContext.getSharedPreferences("mainconfig", android.app.Activity.MODE_PRIVATE).getString("language", null);
            return new String[]{code(chosen), code(Locale.getDefault().getLanguage()), "en"};
        }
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
