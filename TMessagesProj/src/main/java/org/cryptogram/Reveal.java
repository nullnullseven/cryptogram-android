package org.cryptogram;

import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.Layout;
import android.text.TextPaint;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.animation.OvershootInterpolator;

import org.telegram.messenger.MessageObject;

/**
 * Closing the lock: for a moment letters and digits run over the messages and turn into the text.
 * Only a picture over what is drawn anyway: messages, keys and the layout are not touched. UI thread only.
 */
public final class Reveal {

    private static final int DELAY = 200, DURATION = 750, WAIT = 3000;
    private static final char[] LETTERS = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ0123456789".toCharArray();

    /** 0 while nothing is going on, which is almost always. */
    private static long end;
    private static boolean started;
    private static long dialog;

    private static final Path open = new Path();
    private static final Rect visible = new Rect();
    private static final TextPaint paint = new TextPaint();
    private static final char[] line = new char[160];

    private Reveal() {}

    /** The lock has just been closed and the chat is about to be opened again. */
    static void prepare(long dialogId) {
        if (Duress.isActive()) {
            return;
        }
        dialog = dialogId;
        started = false;
        end = SystemClock.elapsedRealtime() + WAIT;
    }

    /** The lock at the top snaps shut. */
    public static void snap(View icon, long dialogId) {
        if (end == 0 || started || dialog != dialogId || icon == null) {
            return;
        }
        icon.setScaleX(0.5f);
        icon.setScaleY(0.5f);
        icon.animate().scaleX(1).scaleY(1).setStartDelay(DELAY).setDuration(400).setInterpolator(new OvershootInterpolator(4))
                .withStartAction(() -> icon.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)).start();
    }

    /** Draws the running letters and leaves only the opened part of the text to the usual drawing. The caller restores the canvas. */
    public static void cover(View cell, MessageObject message, Layout layout, Canvas canvas) {
        if (end == 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now >= end || Duress.isActive()) {
            end = 0;
            return;
        }
        if (message == null || layout == null || message.getDialogId() != dialog || !Groups.isOurs(message.messageOwner)) {
            return;
        }
        if (!started) {
            started = true;
            end = now + DELAY + DURATION;
        }
        cell.invalidate();
        float time = Math.max(0, 1 - (end - now) / (float) DURATION);
        open.rewind();
        if (!canvas.getClipBounds(visible)) {
            return;
        }
        paint.set(layout.getPaint());
        paint.setAlpha(paint.getAlpha() * 3 / 4);
        int seed = (int) (now / 50) * 31 + message.getId();
        for (int i = 0, count = layout.getLineCount(); i < count; i++) {
            int top = layout.getLineTop(i), bottom = layout.getLineBottom(i);
            if (bottom < visible.top || top > visible.bottom) {
                continue;
            }
            float left = layout.getLineLeft(i), right = layout.getLineRight(i);
            // each next line is a little behind the one above
            float part = Math.max(0, Math.min(1, (time - Math.min(i, 10) * 0.04f) / 0.6f));
            float edge = left + (right - left) * part;
            // italics and emoji stick out a little
            open.addRect(left - 20, top - 10, part == 1 ? right + 20 : edge, bottom + 10, Path.Direction.CW);
            if (part == 1) {
                continue;
            }
            int length = Math.min(line.length, layout.getLineEnd(i) - layout.getLineStart(i));
            for (int a = 0; a < length; a++) {
                seed = seed * 1103515245 + 12345;
                line[a] = LETTERS[(seed >>> 16) % LETTERS.length];
            }
            canvas.save();
            canvas.clipRect(edge, top, right, bottom);
            canvas.drawText(line, 0, length, left, layout.getLineBaseline(i), paint);
            canvas.restore();
        }
        canvas.clipPath(open);
    }
}
