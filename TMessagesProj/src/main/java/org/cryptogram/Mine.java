package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class Mine {

    private static final int WAIT = 3;
    private static final long PAUSE = 250;

    private Mine() {}

    public static boolean available(int account, long dialogId, TLRPC.User user, TLRPC.Chat chat) {
        if (Duress.isActive() || DialogObject.isEncryptedDialog(dialogId) || dialogId == AccountInstance.getInstance(account).getUserConfig().getClientUserId()) {
            return false;
        }
        if (chat != null) {
            return !ChatObject.isNotInChat(chat) && !ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isMonoForum(chat);
        }
        return user != null && !UserObject.isReplyUser(user) && !UserObject.isService(user.id) && user.id != UserObject.VERIFY;
    }

    static boolean isMine(int account, long dialogId, TLRPC.Message message, int oldest) {
        if (message == null || message.id <= 0 || !message.out || message.post || message.date < oldest
                || message instanceof TLRPC.TL_messageService || message instanceof TLRPC.TL_messageEmpty
                || message.action != null && !(message.action instanceof TLRPC.TL_messageActionEmpty)
                || MessageObject.getDialogId(message) != dialogId) {
            return false;
        }
        final long self = AccountInstance.getInstance(account).getUserConfig().getClientUserId();
        if (message.from_id == null ? dialogId < 0 : !(message.from_id instanceof TLRPC.TL_peerUser) || message.from_id.user_id != self) {
            return false;
        }
        return !Groups.isOurs(message) || GroupCrypto.isMessage(message.message);
    }

    static final class Server implements MineJob.Net {
        private final AccountInstance account;
        private final long dialogId;
        private final TLRPC.InputPeer peer;
        private final TLRPC.InputChannel channel;
        private final int oldest;
        private TLRPC.TL_messages_affectedMessages affected;
        org.telegram.messenger.Utilities.Callback2<MineJob.Item, TLRPC.Message> seen;

        Server(AccountInstance account, long dialogId) {
            this.account = account;
            this.dialogId = dialogId;
            final MessagesController messages = account.getMessagesController();
            final TLRPC.Chat chat = dialogId < 0 ? messages.getChat(-dialogId) : null;
            peer = messages.getInputPeer(dialogId);
            channel = ChatObject.isChannel(chat) ? messages.getInputChannel(chat) : null;
            final int limit = dialogId > 0 ? messages.revokeTimePmLimit : messages.revokeTimeLimit;
            oldest = channel != null || limit == Integer.MAX_VALUE ? 0 : account.getConnectionsManager().getCurrentTime() - limit + 60;
        }

        private void send(TLObject request, org.telegram.messenger.Utilities.Callback<TLObject> answer) {
            account.getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> answer.run(error == null ? response : null), PAUSE));
        }

        @Override
        public void page(int before, MineJob.Pages pages) {
            final TLObject request;
            if (dialogId > 0) {
                final TLRPC.TL_messages_getHistory history = new TLRPC.TL_messages_getHistory();
                history.peer = peer;
                history.offset_id = before;
                history.limit = MineJob.PART;
                request = history;
            } else {
                final TLRPC.TL_messages_search search = new TLRPC.TL_messages_search();
                search.peer = peer;
                search.q = "";
                search.filter = new TLRPC.TL_inputMessagesFilterEmpty();
                search.from_id = MessagesController.getInputPeer(account.getUserConfig().getCurrentUser());
                search.flags |= 1;
                search.offset_id = before;
                search.limit = MineJob.PART;
                request = search;
            }
            send(request, response -> {
                if (!(response instanceof TLRPC.messages_Messages)) {
                    pages.done(null);
                    return;
                }
                final ArrayList<MineJob.Item> items = new ArrayList<>();
                for (TLRPC.Message message : ((TLRPC.messages_Messages) response).messages) {
                    final MineJob.Item item = new MineJob.Item(message.id, message.date, isMine(account.getCurrentAccount(), dialogId, message, oldest),
                            Groups.isOurs(message) && message.fwd_from == null ? message.message : null);
                    items.add(item);
                    if (seen != null && item.mine) {
                        seen.run(item, message);
                    }
                }
                pages.done(items);
            });
        }

        @Override
        public void delete(ArrayList<Integer> ids, MineJob.Answer answer) {
            final TLObject request;
            if (channel != null) {
                final TLRPC.TL_channels_deleteMessages delete = new TLRPC.TL_channels_deleteMessages();
                delete.channel = channel;
                delete.id = ids;
                request = delete;
            } else {
                final TLRPC.TL_messages_deleteMessages delete = new TLRPC.TL_messages_deleteMessages();
                delete.revoke = true;
                delete.id = ids;
                request = delete;
            }
            send(request, response -> {
                affected = response instanceof TLRPC.TL_messages_affectedMessages ? (TLRPC.TL_messages_affectedMessages) response : null;
                answer.done(response != null);
            });
        }

        @Override
        public void alive(ArrayList<Integer> ids, MineJob.Alive alive) {
            final TLObject request;
            if (channel != null) {
                final TLRPC.TL_channels_getMessages get = new TLRPC.TL_channels_getMessages();
                get.channel = channel;
                get.id = ids;
                request = get;
            } else {
                final TLRPC.TL_messages_getMessages get = new TLRPC.TL_messages_getMessages();
                get.id = ids;
                request = get;
            }
            send(request, response -> {
                if (!(response instanceof TLRPC.messages_Messages) || response instanceof TLRPC.TL_messages_messagesNotModified) {
                    alive.done(null);
                    return;
                }
                final ArrayList<Integer> left = new ArrayList<>();
                for (TLRPC.Message message : ((TLRPC.messages_Messages) response).messages) {
                    if (!(message instanceof TLRPC.TL_messageEmpty)) {
                        left.add(message.id);
                    }
                }
                alive.done(left);
            });
        }

        @Override
        public void forget(ArrayList<Integer> ids, ArrayList<String> secrets) {
            account.getMessagesController().deleteMessages(ids, null, null, dialogId, 0, false, 0, true);
            if (affected != null) {
                if (channel != null) {
                    account.getMessagesController().processNewChannelDifferenceParams(affected.pts, affected.pts_count, channel.channel_id);
                } else {
                    account.getMessagesController().processNewDifferenceParams(-1, affected.pts, -1, affected.pts_count);
                }
                affected = null;
            }
            if (!secrets.isEmpty()) {
                Groups.forgetLater(account.getCurrentAccount(), new HashSet<>(secrets));
            }
        }
    }

    private static final class Session implements MineJob.Watcher {
        private final BaseFragment screen;
        private final Context context;
        private final AccountInstance account;
        private final List<MineJob> jobs = new ArrayList<>();
        private AlertDialog progress;
        private TextView line;
        private int step;
        private boolean deleting, over, whole = true;
        private Runnable after;

        Session(BaseFragment screen, long dialogId, long oldDialogId) {
            this.screen = screen;
            context = screen.getParentActivity();
            account = AccountInstance.getInstance(screen.getCurrentAccount());
            final int now = account.getConnectionsManager().getCurrentTime();
            jobs.add(new MineJob(new Server(account, dialogId), now, this));
            if (oldDialogId < 0 && account.getMessagesController().getChat(-oldDialogId) != null) {
                jobs.add(new MineJob(new Server(account, oldDialogId), now, this));
            }
        }

        private int sum(boolean gone) {
            int sum = 0;
            for (MineJob job : jobs) {
                sum += gone ? job.deleted() : job.count();
            }
            return sum;
        }

        void start() {
            line = new TextView(context);
            line.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18);
            line.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            line.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), AndroidUtilities.dp(8));
            line.setText(t("mine.searching", 0));
            progress = new AlertDialog.Builder(context)
                    .setTitle(t("mine.title"))
                    .setView(line)
                    .setNegativeButton(t("mine.stop"), (dialog, which) -> stop())
                    .create();
            progress.setCancelable(false);
            progress.setCanceledOnTouchOutside(false);
            progress.show();
            jobs.get(0).find();
        }

        private void stop() {
            if (over) {
                return;
            }
            for (MineJob job : jobs) {
                job.stop();
            }
            if (!deleting) {
                over = true;
            }
        }

        private void hide() {
            try {
                progress.dismiss();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }

        private boolean gone() {
            return screen.getParentActivity() == null || screen.getParentActivity().isFinishing() || Duress.isActive();
        }

        @Override
        public void found(int count) {
            line.setText(t("mine.searching", sum(false)));
        }

        @Override
        public void counted(boolean whole) {
            if (over) {
                return;
            }
            if (!whole) {
                over = true;
                hide();
                tell(t("mine.error"));
                return;
            }
            if (++step < jobs.size()) {
                jobs.get(step).find();
                return;
            }
            hide();
            if (gone()) {
                over = true;
            } else if (sum(false) == 0) {
                over = true;
                tell(t("mine.none"));
            } else {
                confirm();
            }
        }

        private void confirm() {
            int first = Integer.MAX_VALUE, last = 0;
            for (MineJob job : jobs) {
                first = Math.min(first, job.firstDate());
                last = Math.max(last, job.lastDate());
            }
            final AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle(t("mine.found", sum(false)))
                    .setMessage(t("mine.period", LocaleController.formatDateForBan(first), LocaleController.formatDateForBan(last)) + "\n\n" + t("mine.sure"))
                    .setPositiveButton(t("mine.delete"), (d, which) -> delete())
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, which) -> over = true)
                    .create();
            dialog.setCanceledOnTouchOutside(false);
            dialog.show();
            final View button = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (button instanceof TextView) {
                ((TextView) button).setTextColor(Theme.getColor(Theme.key_text_RedBold));
                wait((TextView) button, WAIT);
            }
        }

        private void wait(TextView button, int seconds) {
            button.setEnabled(seconds == 0);
            button.setAlpha(seconds == 0 ? 1f : .5f);
            button.setText(seconds == 0 ? t("mine.delete") : t("mine.delete") + " (" + seconds + ")");
            if (seconds > 0) {
                AndroidUtilities.runOnUIThread(() -> wait(button, seconds - 1), 1000);
            }
        }

        private void delete() {
            if (over || deleting || Duress.isActive()) {
                return;
            }
            deleting = true;
            step = 0;
            line = new TextView(context);
            line.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18);
            line.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            line.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), AndroidUtilities.dp(8));
            line.setText(t("mine.deleting", 0, sum(false)));
            progress = new AlertDialog.Builder(context)
                    .setTitle(t("mine.title"))
                    .setView(line)
                    .setNegativeButton(t("mine.stop"), (dialog, which) -> stop())
                    .create();
            progress.setCancelable(false);
            progress.setCanceledOnTouchOutside(false);
            progress.show();
            jobs.get(0).delete();
        }

        @Override
        public void deleted(int count, int all) {
            line.setText(t("mine.deleting", sum(true), sum(false)));
        }

        @Override
        public void finished(boolean whole) {
            this.whole &= whole;
            if (++step < jobs.size()) {
                jobs.get(step).delete();
                if (!jobs.get(step).isRunning()) {
                    step = jobs.size();
                    finish();
                }
                return;
            }
            finish();
        }

        private void finish() {
            if (over) {
                return;
            }
            over = true;
            hide();
            final int gone = sum(true), left = sum(false) - gone;
            if (after != null) {
                after.run();
            }
            tell(t("mine.done", gone) + (left > 0 ? "\n\n" + t("mine.left", left) : ""));
        }

        private void tell(String text) {
            if (gone()) {
                return;
            }
            new AlertDialog.Builder(context).setTitle(t("mine.title")).setMessage(text)
                    .setPositiveButton(LocaleController.getString(R.string.OK), null).show();
        }
    }

    static void delete(BaseFragment screen, long dialogId, List<MineJob.Item> chosen, long oldDialogId, List<MineJob.Item> chosenOld, Runnable after) {
        if (screen.getParentActivity() == null || Duress.isActive()) {
            return;
        }
        final Session session = new Session(screen, dialogId, chosenOld.isEmpty() ? 0 : oldDialogId);
        session.after = after;
        session.jobs.get(0).choose(chosen);
        if (session.jobs.size() > 1) {
            session.jobs.get(1).choose(chosenOld);
        }
        if (session.sum(false) > 0) {
            session.confirm();
        }
    }

    public static void open(BaseFragment screen, long dialogId, long oldDialogId) {
        open(screen, dialogId, oldDialogId, null);
    }

    static void open(BaseFragment screen, long dialogId, long oldDialogId, Runnable after) {
        if (screen.getParentActivity() == null || Duress.isActive()) {
            return;
        }
        final boolean secret = Groups.isLocked(screen.getCurrentAccount(), dialogId);
        screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                .setTitle(t("mine.title"))
                .setMessage(t("mine.text") + (secret ? "\n\n" + t("mine.locked") : ""))
                .setPositiveButton(t("mine.find"), (dialog, which) -> {
                    final Session session = new Session(screen, dialogId, oldDialogId);
                    session.after = after;
                    session.start();
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }
}
