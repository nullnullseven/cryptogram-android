package org.cryptogram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class Peek implements NotificationCenter.NotificationCenterDelegate {

    public static final int RADIUS = 20;
    private static final int[] EVENTS = {NotificationCenter.messagesDeleted, NotificationCenter.didReceiveNewMessages, NotificationCenter.removeAllMessagesFromDialog};

    private final int account;
    private final long dialogId;
    private final Set<Integer> seen = new HashSet<>();
    private final Set<Integer> fresh = new HashSet<>();
    private final Paint picture = new Paint(Paint.FILTER_BITMAP_FLAG), chip = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final Rect edge = new Rect();
    private final Runnable changed;
    private final boolean counts;
    private Bitmap bitmap;
    private boolean held;
    private float downX, downY;

    private Peek(int account, long dialogId, Bitmap bitmap, boolean counts, Runnable changed) {
        this.account = account;
        this.dialogId = dialogId;
        this.bitmap = bitmap;
        this.changed = changed;
        this.counts = counts;
        text.setTextSize(dp(14));
        text.setTypeface(AndroidUtilities.bold());
        for (int event : EVENTS) {
            NotificationCenter.getInstance(account).addObserver(this, event);
        }
    }

    private static boolean fits() {
        return !AndroidUtilities.isTablet() && !AndroidUtilities.isInMultiwindow
                && AndroidUtilities.displaySize.y > AndroidUtilities.displaySize.x && AndroidUtilities.displaySize.y >= dp(640);
    }

    public static Peek of(ChatActivity chat, Runnable changed) {
        final View page = chat == null ? null : chat.getFragmentView();
        if (page == null || chat.getChatListView() == null || chat.chatInputViewsContainer == null || chat.isSecretChat() || chat.isInBubbleMode() || !fits() || page.getWidth() <= 0) {
            return null;
        }
        try {
            final int[] top = new int[2], input = new int[2];
            page.getLocationInWindow(top);
            chat.chatInputViewsContainer.getLocationInWindow(input);
            final int bottom = (int) (input[1] - top[1] + chat.chatInputViewsContainer.getInputBubbleTop() + chat.getChatActivityEnterView().getTopViewHeight());
            final int height = Math.min(AndroidUtilities.displaySize.y / 4 - dp(RADIUS), bottom - AndroidUtilities.statusBarHeight - dp(56));
            if (height < dp(80)) {
                return null;
            }
            final Bitmap bitmap = Bitmap.createBitmap(page.getWidth(), height, Bitmap.Config.ARGB_8888);
            final Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Theme.getColor(Theme.key_windowBackgroundWhite, chat.getResourceProvider()));
            canvas.translate(0, height - bottom);
            page.draw(canvas);
            final Peek peek = new Peek(chat.getCurrentAccount(), chat.getDialogId(), bitmap, !chat.isThreadChat() && chat.getTopicId() == 0, changed);
            peek.see(chat.getReplyMessage());
            for (int i = 0; i < chat.getChatListView().getChildCount(); i++) {
                final View child = chat.getChatListView().getChildAt(i);
                if (child instanceof ChatMessageCell) {
                    peek.see(((ChatMessageCell) child).getMessageObject());
                    if (((ChatMessageCell) child).getCurrentMessagesGroup() != null) {
                        for (MessageObject message : ((ChatMessageCell) child).getCurrentMessagesGroup().messages) {
                            peek.see(message);
                        }
                    }
                }
            }
            return peek;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private void see(MessageObject message) {
        if (message != null) {
            seen.add(message.getId());
            seen.add(message.getReplyMsgId());
        }
    }

    public int height() {
        return bitmap == null || !fits() ? 0 : bitmap.getHeight();
    }

    public void draw(Canvas canvas, int top, float alpha) {
        if (height() == 0) {
            return;
        }
        picture.setAlpha((int) (0xFF * alpha));
        canvas.drawBitmap(bitmap, 0, top, picture);
        edge.set(0, bitmap.getHeight() - 1, bitmap.getWidth(), bitmap.getHeight());
        box.set(0, top + bitmap.getHeight(), bitmap.getWidth(), top + bitmap.getHeight() + dp(RADIUS));
        canvas.drawBitmap(bitmap, edge, box, picture);
        if (!fresh.isEmpty()) {
            final String line = LocaleController.formatPluralString("NewMessages", fresh.size());
            final float width = text.measureText(line) + dp(28), left = (bitmap.getWidth() - width) / 2f;
            box.set(left, top + dp(10), left + width, top + dp(42));
            chip.setColor(Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton), alpha));
            text.setColor(Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_buttonText), alpha));
            canvas.drawRoundRect(box, dp(16), dp(16), chip);
            canvas.drawText(line, left + dp(14), box.centerY() - (text.ascent() + text.descent()) / 2f, text);
        }
    }

    public boolean touch(MotionEvent event, int bottom, Runnable back) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            held = height() > 0 && event.getY() < bottom;
            downX = event.getX();
            downY = event.getY();
            return held;
        }
        if (!held) {
            return false;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            held = false;
            if (event.getActionMasked() == MotionEvent.ACTION_UP && Math.abs(event.getX() - downX) < AndroidUtilities.touchSlop && Math.abs(event.getY() - downY) < AndroidUtilities.touchSlop) {
                back.run();
            }
        }
        return true;
    }

    public void close() {
        for (int event : EVENTS) {
            NotificationCenter.getInstance(account).removeObserver(this, event);
        }
        bitmap = null;
        seen.clear();
        fresh.clear();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (bitmap == null) {
            return;
        }
        if (id == NotificationCenter.removeAllMessagesFromDialog) {
            if ((Long) args[0] == dialogId) {
                close();
                changed.run();
            }
        } else if (id == NotificationCenter.messagesDeleted) {
            final long channel = (Long) args[1];
            if (!(Boolean) args[2] && (channel == 0 || channel == -dialogId)) {
                final List<Integer> gone = new ArrayList<>((ArrayList<Integer>) args[0]);
                fresh.removeAll(gone);
                if (gone.stream().anyMatch(seen::contains)) {
                    close();
                }
                changed.run();
            }
        } else if (counts && (Long) args[0] == dialogId && !(Boolean) args[2]) {
            final ArrayList<MessageObject> messages = new ArrayList<>((ArrayList<MessageObject>) args[1]);
            Groups.removeService(messages);
            Blocked.remove(messages);
            for (MessageObject message : messages) {
                if (!message.isOut()) {
                    fresh.add(message.getId());
                }
            }
            changed.run();
        }
    }
}
