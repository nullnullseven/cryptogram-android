package org.cryptogram;

import android.util.SparseIntArray;

import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeColors;
import org.telegram.ui.MainTabsActivity;

/**
 * The look "Cryptogram": Telegram's own night theme in calm violet and green colours.
 * It lies over the chosen theme: neither the choice of the user nor Telegram's servers know about it, and with the
 * spare passcode the chosen theme is back.
 */
public final class Cyber {

    /** Every colour lies between the dark ground and one of these; nothing is black or white, so the eyes do not get tired. */
    private static final int GROUND = 0x0d0c18, SURFACE = 0xb9a8ff, TEXT = 0xd8d6e6, GREEN = 0x62e3a2, GREEN_GROUND = 0x1b7a4f, VIOLET = 0xd3b2e6;
    private static final int OUT = 0xff46365f, OUT_1 = 0xff51365f, OUT_2 = 0xff3f3a68, OUT_3 = 0xff3a3a62;
    private static final int WALL = 0xff14121f, WALL_1 = 0xff1d1730, WALL_2 = 0xff13212b, WALL_3 = 0xff241829;

    private static SparseIntArray cache;
    private static volatile boolean broken;

    private Cyber() {}

    /** On or off, at once on all screens. The chosen theme is neither changed nor saved. */
    public static void switchTo(boolean on, INavigationLayout layout) {
        Extras.setCyberLook(on);
        Theme.refreshThemeColors();
        if (layout != null) {
            if (layout.getLastFragment() instanceof MainTabsActivity) {
                ((MainTabsActivity) layout.getLastFragment()).clearAllHiddenFragments(); // built again in the new colours
            }
            final INavigationLayout.ThemeAnimationSettings repaint = new INavigationLayout.ThemeAnimationSettings(Theme.getActiveTheme(), -1, false, true);
            repaint.applyTheme = repaint.applyTrulyTheme = false;
            layout.animateThemedValues(repaint, null);
        }
    }

    public static boolean on() {
        return !broken && Extras.cyberLook();
    }

    /** A fresh table of colours, null if the usual theme has to be shown. */
    public static synchronized SparseIntArray colors() {
        if (!on()) {
            return null;
        }
        if (cache == null) {
            try {
                cache = build();
            } catch (Exception e) {
                FileLog.e(e);
                broken = true; // the usual theme is shown, and nobody thinks otherwise
                return null;
            }
        }
        return cache.clone();
    }

    private static SparseIntArray build() {
        Theme.ThemeInfo night = Theme.getTheme("Night");
        SparseIntArray source = Theme.getThemeFileValues(null, night.assetName, null);
        SparseIntArray colors = source.clone();
        Theme.ThemeAccent accent = new Theme.ThemeAccent(night.themeAccentsMap.get(0));
        accent.info = null;
        accent.parentTheme = night;
        accent.accentColor = night.accentBaseColor;
        accent.accentColor2 = 0;
        accent.myMessagesAccentColor = OUT;
        accent.myMessagesGradientAccentColor1 = OUT_1;
        accent.myMessagesGradientAccentColor2 = OUT_2;
        accent.myMessagesGradientAccentColor3 = OUT_3;
        accent.myMessagesAnimated = false;
        accent.backgroundOverrideColor = WALL;
        accent.backgroundGradientOverrideColor1 = WALL_1;
        accent.backgroundGradientOverrideColor2 = WALL_2;
        accent.backgroundGradientOverrideColor3 = WALL_3;
        accent.backgroundRotation = 45;
        accent.fillAccentColors(source, colors);
        for (int key = 0; key < Theme.colorsCount; key++) {
            String name = ThemeColors.getStringName(key);
            if (name == null) {
                continue;
            }
            int index = colors.indexOfKey(key);
            if (index >= 0) {
                colors.put(key, tone(name, colors.valueAt(index)));
            } else if (colors.indexOfKey(Theme.getFallbackKey(key)) < 0 && isBlue(Theme.getDefaultColor(key))) {
                // the night theme leaves these to Telegram's usual blue
                colors.put(key, tone(name, Theme.getDefaultColor(key)));
            }
        }
        return colors;
    }

    static boolean isBlue(int color) {
        int r = color >> 16 & 0xff, g = color >> 8 & 0xff, b = color & 0xff;
        return color >>> 24 != 0 && b >= g && g >= r && b - r >= 24 && b - r >= b * 0.2f;
    }

    /** Telegram's colour in the new tone; transparency stays. */
    static int tone(String name, int color) {
        if (name.startsWith("chat_wallpaper") || name.startsWith("key_chat_wallpaper") || name.equals("wallpaperFileOffset")
                || name.equals("chat_outBubble") || name.startsWith("chat_outBubbleGradient") || name.equals("chat_compact_outBackground")
                || name.contains("Shadow") || name.startsWith("statisticChartLine") || name.startsWith("color_") || name.startsWith("premium")) {
            return color;
        }
        if (name.equals("switchTrackChecked")) {
            return 0xff36a873;
        }
        if (name.equals("chat_inBubble")) {
            return 0xff2a2742; // has to stand out against the wallpaper
        }
        int alpha = color & 0xff000000;
        int r = color >> 16 & 0xff, g = color >> 8 & 0xff, b = color & 0xff;
        int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        float light = max / 255f;
        if (max - min < 24 || max - min < max * 0.2f) {
            if (light < 0.3f) {
                return alpha | mix(GROUND, SURFACE, light * 0.85f);
            }
            if (name.startsWith("switchTrack") || name.startsWith("radioBackground") || name.startsWith("dialogRadioBackground")) {
                return alpha | mix(GROUND, TEXT, light * 0.8f); // off has to be dimmer than on
            }
            // small grey letters have to be easy to read: lighter than Telegram's, and less transparent
            if (alpha != 0xff000000 && light > 0.9f && (name.contains("Text") || name.contains("Subtitle") || name.contains("Hint") || name.contains("Title"))) {
                alpha = Math.min(0xff, (color >>> 24) * 3 / 2) << 24;
            }
            return alpha | mix(GROUND, TEXT, light + 0.7f * light * (1 - light));
        }
        // people keep their different colours
        if (isBlue(color) && !name.startsWith("avatar_background") && !name.startsWith("avatar_nameInMessage")) {
            boolean out = name.startsWith("chat_out") || name.equals("chat_messageLinkOut");
            int to = out ? VIOLET : GREEN;
            if (light < 0.5f) {
                return alpha | mix(GROUND, to, light * 0.7f);
            }
            if (isGround(name)) {
                return alpha | (out ? mix(GROUND, VIOLET, 0.5f) : GREEN_GROUND);
            }
            return alpha | mix(GROUND, to, Math.min(1, light + 0.05f));
        }
        return alpha | mix(color & 0xffffff, GROUND, 0.14f);
    }

    /** Light letters or icons are drawn on it. */
    private static boolean isGround(String name) {
        if (name.startsWith("windowBackgroundWhite") || name.contains("Text") || name.contains("Icon") && !name.contains("Background")) {
            return false;
        }
        return name.contains("Background") || name.contains("background") || name.contains("Counter") || name.contains("addButton")
                || name.contains("ButtonPrimary") || name.contains("Loader") || name.contains("Badge") || name.contains("badge")
                || name.contains("switchTrack") && name.endsWith("Checked") || name.equals("chat_messagePanelSend")
                || name.equals("chat_attachMediaBanBackground") || name.equals("chats_verifiedBackground");
    }

    private static int mix(int from, int to, float part) {
        int result = 0;
        for (int shift = 16; shift >= 0; shift -= 8) {
            int a = from >> shift & 0xff, b = to >> shift & 0xff;
            result |= Math.round(a + (b - a) * part) << shift;
        }
        return result;
    }
}
