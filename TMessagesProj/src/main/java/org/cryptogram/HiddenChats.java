package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.os.Bundle;
import android.view.View;

import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.TopicsFragment;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

public class HiddenChats extends UniversalFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int ADD = 1, TELL = 2, PASSWORD = 3, OFF = 4, SPARE = 5, CHAT = 100;
    private static final int[] EVENTS = {NotificationCenter.dialogsNeedReload, NotificationCenter.updateInterfaces};
    private final Set<Long> asked = new HashSet<>();

    @Override
    public boolean onFragmentCreate() {
        if (Duress.isActive() || !Hidden.isOpen()) {
            return false;
        }
        for (int event : EVENTS) {
            getNotificationCenter().addObserver(this, event);
        }
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        for (int event : EVENTS) {
            getNotificationCenter().removeObserver(this, event);
        }
        super.onFragmentDestroy();
        Hidden.leave();
    }

    @Override
    public View createView(Context context) {
        final View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        update();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (!isPaused) {
            update();
        }
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected CharSequence getTitle() {
        return t("hide.title");
    }

    private ArrayList<TLRPC.Dialog> dialogs() {
        final Set<Long> ids = new HashSet<>(Hidden.shown(currentAccount));
        final ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>();
        final Set<Long> found = new HashSet<>();
        for (int i = 0; i < getMessagesController().dialogs_dict.size(); i++) {
            final TLRPC.Dialog dialog = getMessagesController().dialogs_dict.valueAt(i);
            if (dialog == null) {
                continue;
            }
            final TLRPC.EncryptedChat secret = DialogObject.isEncryptedDialog(dialog.id) ? getMessagesController().getEncryptedChat(DialogObject.getEncryptedChatId(dialog.id)) : null;
            if ((ids.contains(dialog.id) || secret != null && ids.contains(secret.user_id)) && found.add(dialog.id)) {
                dialogs.add(dialog);
            }
        }
        for (long id : ids) {
            final TLRPC.Chat chat = id < 0 ? getMessagesController().getChat(-id) : null;
            if (!found.contains(id) && (chat == null || chat.migrated_to == null)) {
                final TLRPC.Dialog dialog = new TLRPC.TL_dialog();
                dialog.id = id;
                dialogs.add(dialog);
            }
        }
        dialogs.sort((a, b) -> a.last_message_date != b.last_message_date ? Integer.compare(b.last_message_date, a.last_message_date) : Long.compare(a.id, b.id));
        return dialogs;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final ArrayList<TLRPC.Dialog> dialogs = dialogs();
        for (TLRPC.Dialog dialog : dialogs) {
            final TLRPC.EncryptedChat secret = DialogObject.isEncryptedDialog(dialog.id) ? getMessagesController().getEncryptedChat(DialogObject.getEncryptedChatId(dialog.id)) : null;
            final long peer = secret != null ? secret.user_id : dialog.id;
            if (peer > 0 ? getMessagesController().getUser(peer) == null : getMessagesController().getChat(-peer) == null) {
                if (asked.add(peer)) {
                    Phones.loaded(currentAccount, peer, this::update);
                }
                continue;
            }
            final UItem item = UItem.asFilterChat(true, peer);
            item.id = CHAT;
            item.longValue = dialog.id;
            final int unread = getMessagesController().getDialogUnreadCount(dialog);
            item.subtext = (secret != null ? "🔒 " : "") + (unread > 0 ? t("hide.unread", unread)
                    : dialog.last_message_date > 0 ? LocaleController.stringForMessageListDate(dialog.last_message_date) : t("hide.open"));
            items.add(item);
        }
        items.add(UItem.asShadow(t(dialogs.isEmpty() ? "hide.empty" : "hide.use")));
        if (Hidden.isRescued()) {
            items.add(UItem.asButton(OFF, R.drawable.msg_reset, t("hide.back")).accent());
            items.add(UItem.asShadow(t("hide.master")));
            return;
        }
        items.add(UItem.asButton(ADD, R.drawable.msg_add, t("hide.choose")).accent());
        items.add(UItem.asCheck(TELL, t("hide.tell")).setChecked(Hidden.tells()));
        items.add(UItem.asButton(PASSWORD, R.drawable.msg_edit, t("box.change")));
        items.add(UItem.asShadow(t("hide.tellNote")));
        items.add(UItem.asButton(SPARE, R.drawable.msg_secret, t("hide.spare")));
        items.add(UItem.asShadow(t("hide.spareNote")));
        items.add(UItem.asButton(OFF, t("hide.off")).red());
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == CHAT) {
            open(item.longValue);
        } else if (item.id == ADD) {
            presentFragment(HiddenGuide.select(currentAccount, ids -> Hidden.add(currentAccount, ids)));
        } else if (item.id == TELL) {
            Hidden.setTells(!Hidden.tells());
            update();
        } else if (item.id == PASSWORD) {
            Hidden.make(this, Hidden.CHANGE, key -> {
                if (!Hidden.change(key)) {
                    return;
                }
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, t("hide.changed")).show();
                update();
            });
        } else if (item.id == SPARE) {
            Hidden.makeSpare(this);
        } else if (item.id == OFF) {
            showDialog(new AlertDialog.Builder(getParentActivity()).setTitle(t(Hidden.isRescued() ? "hide.back" : "hide.off")).setMessage(t("hide.offText"))
                    .setPositiveButton(LocaleController.getString(R.string.OK), (d, w) -> {
                        Hidden.showAll();
                        finishFragment();
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null).create());
        }
    }

    private void open(long dialogId) {
        final Bundle args = new Bundle();
        if (DialogObject.isEncryptedDialog(dialogId)) {
            args.putInt("enc_id", DialogObject.getEncryptedChatId(dialogId));
        } else if (dialogId > 0) {
            args.putLong("user_id", dialogId);
        } else {
            args.putLong("chat_id", -dialogId);
        }
        if (getMessagesController().checkCanOpenChat(args, this)) {
            presentFragment(dialogId < 0 && getMessagesController().isForum(dialogId) ? TopicsFragment.getTopicsOrChat(this, args) : new ChatActivity(args));
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item.id != CHAT) {
            return false;
        }
        ItemOptions.makeOptions(this, view).add(R.drawable.msg_view_file, t("hide.show"), () -> {
            Hidden.show(currentAccount, item.dialogId);
            update();
        }).show();
        return true;
    }
}
