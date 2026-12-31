package org.cryptogram;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.support.LongSparseIntArray;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class Blocked {

    public static final int GAP = 900;

    @SuppressWarnings("unchecked")
    private static final Set<Long>[] people = new Set[UserConfig.MAX_ACCOUNT_COUNT];
    private static final boolean[] watched = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private Blocked() {}

    public static final class Gap extends View {
        public MessageObject message;

        public Gap(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onMeasure(int width, int height) {
            setMeasuredDimension(MeasureSpec.getSize(width), 0);
        }
    }

    public static boolean hides(MessageObject message) {
        if (message == null || message.messageOwner == null || !Extras.hidesBlocked()) {
            return false;
        }
        final long dialogId = message.getDialogId(), from = MessageObject.getPeerId(message.messageOwner.from_id);
        return hides(message.currentAccount, dialogId, from, message.contentType, message.isOutOwner());
    }

    static boolean hides(int account, long dialogId, long from, int kind, boolean out) {
        if (dialogId >= 0 || from == 0 || from == dialogId || kind != 0 || out) {
            return false;
        }
        final Set<Long> list = people[account];
        if (list == null) {
            AndroidUtilities.runOnUIThread(() -> load(account));
            return false;
        }
        return list.contains(from);
    }

    public static void remove(Collection<MessageObject> messages) {
        if (messages != null && Extras.hidesBlocked()) {
            messages.removeIf(Blocked::hides);
        }
    }

    public static void start() {
        if (!Extras.hidesBlocked()) {
            return;
        }
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (UserConfig.getInstance(account).isClientActivated()) {
                load(account);
            }
        }
    }

    private static void load(int account) {
        if (watched[account]) {
            return;
        }
        watched[account] = true;
        people[account] = Collections.emptySet();
        final MessagesController messages = MessagesController.getInstance(account);
        NotificationCenter.getInstance(account).addObserver((id, a, args) -> update(account), NotificationCenter.blockedUsersDidLoad);
        NotificationCenter.getInstance(account).addObserver((id, a, args) -> people[account] = Collections.emptySet(), NotificationCenter.appDidLogout);
        update(account);
        if (!messages.blockedEndReached) {
            messages.getBlockedPeers(messages.blockePeers.size() == 0);
        }
    }

    private static void update(int account) {
        final MessagesController messages = MessagesController.getInstance(account);
        final LongSparseIntArray now = messages.blockePeers;
        final Set<Long> list = new HashSet<>();
        if (!messages.blockedEndReached) {
            list.addAll(people[account]);
        }
        for (int i = 0; i < now.size(); i++) {
            list.add(now.keyAt(i));
        }
        if (!list.equals(people[account])) {
            people[account] = list;
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        }
        if (!messages.blockedEndReached && now.size() > 0 && Extras.hidesBlocked()) {
            AndroidUtilities.runOnUIThread(() -> messages.getBlockedPeers(false));
        }
    }
}
