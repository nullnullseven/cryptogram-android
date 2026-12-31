package org.cryptogram;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.util.Base64;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

public final class Sealed implements SharedPreferences {

    public interface Raw {
        SharedPreferences open(String name);
    }

    static final String START = "sealed_";
    private static final String BODY = "page", PURPOSE = "settings";
    private static final int STEP = 4096;
    private static final Set<String> OWN = new HashSet<>(Arrays.asList("cryptogram_vault", "cryptogram_page"));
    private static final String[] FOREIGN = {START, "gramwallet_", "WebView", "Firebase"};

    private static final Map<String, Sealed> all = new ConcurrentHashMap<>();
    private static volatile Raw raw;

    private final String name;
    private final WeakHashMap<OnSharedPreferenceChangeListener, Boolean> listeners = new WeakHashMap<>();
    private Map<String, Object> map;
    private SharedPreferences plain, shut;

    private Sealed(String name) {
        this.name = name;
    }

    static boolean covers(String name) {
        if (name == null || OWN.contains(name) || name.indexOf('.') >= 0) {
            return false;
        }
        for (String start : FOREIGN) {
            if (name.startsWith(start)) {
                return false;
            }
        }
        return true;
    }

    public static SharedPreferences get(String name, Raw raw) {
        if (!covers(name) || Process.myUid() % 100_000 >= 90_000) {
            return raw.open(name);
        }
        Sealed.raw = raw;
        return all.computeIfAbsent(name, Sealed::new);
    }

    private static File folder() {
        return new File(ApplicationLoader.getFilesDirFixed().getParentFile(), "shared_prefs");
    }

    static Set<String> saved() {
        final Set<String> names = new HashSet<>();
        final String[] files = folder().list();
        if (files != null) {
            for (String file : files) {
                final String end = file.endsWith(".xml") ? ".xml" : file.endsWith(".xml.bak") ? ".xml.bak" : null;
                if (end != null) {
                    names.add(file.substring(0, file.length() - end.length()));
                }
            }
        }
        return names;
    }

    private static void delete(String name) {
        if (Build.VERSION.SDK_INT >= 24) {
            ApplicationLoader.applicationContext.deleteSharedPreferences(name);
        } else {
            raw.open(name).edit().clear().commit();
        }
        for (String end : new String[]{".xml", ".xml.bak"}) {
            new File(folder(), name + end).delete();
        }
    }

    static void forget() {
        for (String name : saved()) {
            if (name.startsWith(START)) {
                delete(name);
            }
        }
    }

    public static void settle() {
        if (raw == null) {
            ApplicationLoader.applicationContext.getSharedPreferences("cryptogram", Context.MODE_PRIVATE);
        }
        final boolean seals = Vault.sealsSession();
        for (String name : saved()) {
            try {
                if (seals && covers(name)) {
                    ((Sealed) get(name, raw)).ready();
                } else if (!seals && name.startsWith(START)) {
                    final String text = raw.open(name).getString(BODY, null);
                    final Object[] was = text == null ? null : unpack(text);
                    if (was != null && Vault.name((String) was[0]).equals(name)) {
                        ((Sealed) get((String) was[0], raw)).ready();
                    }
                }
            } catch (Exception e) {
                FileLog.e("settings: " + e.getClass().getSimpleName());
            }
        }
        Cache.settle();
    }

    private synchronized boolean ready() {
        if (map != null || plain != null) {
            return true;
        }
        if (ApplicationLoader.applicationContext == null || Box.isClosed()) {
            return false;
        }
        final boolean seals = Vault.sealsSession();
        final SharedPreferences open = raw.open(name);
        final String hidden = Vault.name(name);
        final Map<String, ?> was = open.getAll();
        if (!seals) {
            if (hidden != null && saved().contains(hidden)) {
                final Map<String, Object> old = read(raw.open(hidden));
                if (old != null) {
                    old.putAll(copy(was));
                }
                if (old == null || put(open, old)) {
                    delete(hidden);
                }
            }
            plain = open;
            return true;
        }
        shut = raw.open(hidden);
        final Map<String, Object> old = read(shut);
        map = old == null ? new HashMap<>() : old;
        if (!was.isEmpty()) {
            map.putAll(copy(was));
            if (!store(true) || !map.equals(read(shut))) {
                map = null;
                plain = open;
                return true;
            }
        }
        if (saved().contains(name)) {
            delete(name);
        }
        return true;
    }

    private static Map<String, Object> copy(Map<String, ?> from) {
        final Map<String, Object> to = new HashMap<>();
        for (Map.Entry<String, ?> e : from.entrySet()) {
            to.put(e.getKey(), own(e.getValue()));
        }
        return to;
    }

    private static Object own(Object value) {
        return value instanceof Set ? new HashSet<>((Set<?>) value) : value;
    }

    private static boolean put(SharedPreferences to, Map<String, Object> from) {
        final Editor editor = to.edit();
        fill(editor, from);
        return editor.commit();
    }

    @SuppressWarnings("unchecked")
    private static void fill(Editor editor, Map<String, Object> from) {
        for (Map.Entry<String, Object> e : from.entrySet()) {
            final Object value = e.getValue();
            if (value instanceof String) {
                editor.putString(e.getKey(), (String) value);
            } else if (value instanceof Set) {
                editor.putStringSet(e.getKey(), (Set<String>) value);
            } else if (value instanceof Integer) {
                editor.putInt(e.getKey(), (Integer) value);
            } else if (value instanceof Long) {
                editor.putLong(e.getKey(), (Long) value);
            } else if (value instanceof Float) {
                editor.putFloat(e.getKey(), (Float) value);
            } else {
                editor.putBoolean(e.getKey(), (Boolean) value);
            }
        }
    }

    private Map<String, Object> read(SharedPreferences from) {
        final String text = from.getString(BODY, null);
        final Object[] page = text == null ? null : unpack(text);
        if (page == null || !name.equals(page[0])) {
            return null;
        }
        @SuppressWarnings("unchecked") final Map<String, Object> values = (Map<String, Object>) page[1];
        return values;
    }

    private boolean store(boolean now) {
        try {
            final Editor editor = shut.edit().putString(BODY, pack(name, map));
            if (now) {
                return editor.commit();
            }
            editor.apply();
            return true;
        } catch (Exception e) {
            FileLog.e("settings: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static void text(DataOutputStream out, String text) throws IOException {
        final byte[] bytes = new byte[text.length() * 2];
        ByteBuffer.wrap(bytes).asCharBuffer().put(text);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String text(DataInputStream in) throws IOException {
        final byte[] bytes = new byte[size(in)];
        in.readFully(bytes);
        return ByteBuffer.wrap(bytes).asCharBuffer().toString();
    }

    private static int size(DataInputStream in) throws IOException {
        final int size = in.readInt();
        if (size < 0 || size > in.available()) {
            throw new IOException("damaged");
        }
        return size;
    }

    static String pack(String name, Map<String, Object> values) throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        text(out, name);
        out.writeInt(values.size());
        for (Map.Entry<String, Object> e : values.entrySet()) {
            final Object value = e.getValue();
            text(out, e.getKey());
            if (value instanceof String) {
                out.writeByte(0);
                text(out, (String) value);
            } else if (value instanceof Set) {
                out.writeByte(1);
                out.writeInt(((Set<?>) value).size());
                for (Object item : (Set<?>) value) {
                    out.writeBoolean(item != null);
                    if (item != null) {
                        text(out, (String) item);
                    }
                }
            } else if (value instanceof Integer) {
                out.writeByte(2);
                out.writeInt((Integer) value);
            } else if (value instanceof Long) {
                out.writeByte(3);
                out.writeLong((Long) value);
            } else if (value instanceof Float) {
                out.writeByte(4);
                out.writeInt(Float.floatToRawIntBits((Float) value));
            } else {
                out.writeByte(5);
                out.writeBoolean((Boolean) value);
            }
        }
        out.write(new byte[STEP - bytes.size() % STEP]);
        return Base64.encodeToString(Vault.seal(PURPOSE, bytes.toByteArray()), Base64.NO_WRAP);
    }

    static Object[] unpack(String text) {
        try {
            final DataInputStream in = new DataInputStream(new ByteArrayInputStream(Vault.unseal(PURPOSE, Base64.decode(text, Base64.NO_WRAP))));
            final String name = text(in);
            final int count = size(in);
            final Map<String, Object> values = new HashMap<>();
            for (int i = 0; i < count; i++) {
                final String key = text(in);
                switch (in.readByte()) {
                    case 0:
                        values.put(key, text(in));
                        break;
                    case 1:
                        final int items = size(in);
                        final Set<String> set = new HashSet<>();
                        for (int j = 0; j < items; j++) {
                            set.add(in.readBoolean() ? text(in) : null);
                        }
                        values.put(key, set);
                        break;
                    case 2:
                        values.put(key, in.readInt());
                        break;
                    case 3:
                        values.put(key, in.readLong());
                        break;
                    case 4:
                        values.put(key, Float.intBitsToFloat(in.readInt()));
                        break;
                    case 5:
                        values.put(key, in.readBoolean());
                        break;
                    default:
                        throw new IOException("damaged");
                }
            }
            return new Object[]{name, values};
        } catch (Exception e) {
            FileLog.e("settings: " + e.getClass().getSimpleName());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private synchronized <T> T value(String key, T other) {
        final Object value = map == null ? null : map.get(key);
        return value == null ? other : (T) own(value);
    }

    @Override
    public synchronized Map<String, ?> getAll() {
        return ready() ? plain != null ? plain.getAll() : copy(map) : new HashMap<>();
    }

    @Override
    public synchronized String getString(String key, String other) {
        return ready() && plain != null ? plain.getString(key, other) : value(key, other);
    }

    @Override
    public synchronized Set<String> getStringSet(String key, Set<String> other) {
        return ready() && plain != null ? plain.getStringSet(key, other) : value(key, other);
    }

    @Override
    public synchronized int getInt(String key, int other) {
        return ready() && plain != null ? plain.getInt(key, other) : value(key, (Integer) other);
    }

    @Override
    public synchronized long getLong(String key, long other) {
        return ready() && plain != null ? plain.getLong(key, other) : value(key, (Long) other);
    }

    @Override
    public synchronized float getFloat(String key, float other) {
        return ready() && plain != null ? plain.getFloat(key, other) : value(key, (Float) other);
    }

    @Override
    public synchronized boolean getBoolean(String key, boolean other) {
        return ready() && plain != null ? plain.getBoolean(key, other) : value(key, (Boolean) other);
    }

    @Override
    public synchronized boolean contains(String key) {
        return ready() && (plain != null ? plain.contains(key) : map.containsKey(key));
    }

    @Override
    public synchronized void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        listeners.put(listener, true);
    }

    @Override
    public synchronized void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        listeners.remove(listener);
    }

    @Override
    public Editor edit() {
        return new Change();
    }

    private boolean change(Map<String, Object> puts, boolean clears, boolean now) {
        final List<String> changed = new ArrayList<>();
        final List<OnSharedPreferenceChangeListener> told;
        final boolean result;
        synchronized (this) {
            if (!ready()) {
                return false;
            }
            if (plain != null) {
                final Editor editor = plain.edit();
                if (clears) {
                    editor.clear();
                }
                final Map<String, Object> kept = new HashMap<>();
                for (Map.Entry<String, Object> e : puts.entrySet()) {
                    if (e.getValue() == null) {
                        editor.remove(e.getKey());
                    } else {
                        kept.put(e.getKey(), e.getValue());
                    }
                    changed.add(e.getKey());
                }
                fill(editor, kept);
                if (now) {
                    result = editor.commit();
                } else {
                    editor.apply();
                    result = true;
                }
            } else {
                if (clears) {
                    for (String key : map.keySet()) {
                        if (!puts.containsKey(key)) {
                            changed.add(key);
                        }
                    }
                    map.clear();
                }
                for (Map.Entry<String, Object> e : puts.entrySet()) {
                    final Object value = own(e.getValue()), old = value == null ? map.remove(e.getKey()) : map.put(e.getKey(), value);
                    if (clears || !Objects.equals(old, value)) {
                        changed.add(e.getKey());
                    }
                }
                result = changed.isEmpty() && !now || store(now);
            }
            told = listeners.isEmpty() ? Collections.emptyList() : new ArrayList<>(listeners.keySet());
        }
        if (!told.isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> {
                for (OnSharedPreferenceChangeListener listener : told) {
                    for (String key : changed) {
                        listener.onSharedPreferenceChanged(this, key);
                    }
                }
            });
        }
        return result;
    }

    private final class Change implements Editor {
        private final Map<String, Object> puts = new HashMap<>();
        private boolean clears;

        private synchronized Editor set(String key, Object value) {
            puts.put(key, own(value));
            return this;
        }

        @Override
        public Editor putString(String key, String value) {
            return set(key, value);
        }

        @Override
        public Editor putStringSet(String key, Set<String> value) {
            return set(key, value);
        }

        @Override
        public Editor putInt(String key, int value) {
            return set(key, value);
        }

        @Override
        public Editor putLong(String key, long value) {
            return set(key, value);
        }

        @Override
        public Editor putFloat(String key, float value) {
            return set(key, value);
        }

        @Override
        public Editor putBoolean(String key, boolean value) {
            return set(key, value);
        }

        @Override
        public Editor remove(String key) {
            return set(key, null);
        }

        @Override
        public synchronized Editor clear() {
            clears = true;
            return this;
        }

        private synchronized boolean write(boolean now) {
            final boolean result = change(puts, clears, now);
            puts.clear();
            clears = false;
            return result;
        }

        @Override
        public boolean commit() {
            return write(true);
        }

        @Override
        public void apply() {
            write(false);
        }
    }
}
