package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.FlagSecureReason;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.List;

public class TrailChat extends UniversalFragment {

    private static final int MORE = 1, CHOSEN = 2, ALL = 3, MESSAGE = 100;

    private static final class Line {
        long dialogId;
        MineJob.Item item;
        String text;
        boolean chosen;
    }

    private final List<Line> lines = new ArrayList<>();
    private long dialogId, oldId, reading;
    private int before, turn;
    private boolean loading, whole, failed;
    private FlagSecureReason secure;

    static TrailChat of(long dialogId, long oldId) {
        final Bundle args = new Bundle();
        args.putLong("dialog_id", dialogId);
        args.putLong("old_id", oldId);
        final TrailChat screen = new TrailChat();
        screen.arguments = args;
        return screen;
    }

    @Override
    public boolean onFragmentCreate() {
        dialogId = arguments.getLong("dialog_id");
        oldId = arguments.getLong("old_id");
        return !Duress.isActive() && !Hidden.hides(currentAccount, dialogId) && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        final View view = super.createView(context);
        listView.setSections();
        secure = new FlagSecureReason(getParentActivity().getWindow(), () -> Groups.hidesScreen(currentAccount, dialogId));
        reload();
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (secure != null) {
            secure.attach();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (secure != null) {
            secure.detach();
        }
    }

    @Override
    public void onFragmentDestroy() {
        turn++;
        super.onFragmentDestroy();
    }

    private void reload() {
        turn++;
        lines.clear();
        reading = dialogId;
        before = 0;
        loading = whole = failed = false;
        load();
    }

    private void load() {
        if (loading || whole || Duress.isActive()) {
            return;
        }
        loading = true;
        failed = false;
        final int now = turn;
        final long from = reading;
        final ArrayList<Line> page = new ArrayList<>();
        final Mine.Server server = new Mine.Server(AccountInstance.getInstance(currentAccount), from);
        server.seen = (item, message) -> {
            if (now == turn) {
                page.add(line(from, item, message));
            }
        };
        server.page(before, items -> {
            if (now != turn) {
                return;
            }
            loading = false;
            if (items == null) {
                failed = true;
                update();
                return;
            }
            int least = Integer.MAX_VALUE;
            for (MineJob.Item item : items) {
                if (item.id > 0) {
                    least = Math.min(least, item.id);
                }
            }
            lines.addAll(page);
            if (least != Integer.MAX_VALUE && (before == 0 || least < before)) {
                before = least;
            } else if (reading == dialogId && oldId != 0) {
                reading = oldId;
                before = 0;
            } else {
                whole = true;
            }
            update();
            if (page.isEmpty()) {
                load();
            }
        });
        update();
    }

    private Line line(long from, MineJob.Item item, TLRPC.Message message) {
        final Line line = new Line();
        line.dialogId = from;
        line.item = item;
        final MessageObject object = new MessageObject(currentAccount, message, false, false);
        CharSequence text = TextUtils.isEmpty(object.caption) ? object.messageText : object.caption;
        text = text == null ? "" : text.toString().replace('\n', ' ');
        line.text = LocaleController.formatDateChat(item.date, true) + " · " + (text.length() > 200 ? text.subSequence(0, 200) : text);
        return line;
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private int chosen() {
        int count = 0;
        for (Line line : lines) {
            count += line.chosen ? 1 : 0;
        }
        return count;
    }

    @Override
    protected CharSequence getTitle() {
        final TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
        return chat == null ? t("trail.title") : chat.title;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (Duress.isActive() || Hidden.hides(currentAccount, dialogId)) {
            return;
        }
        final int chosen = chosen();
        if (!lines.isEmpty()) {
            items.add(UItem.asButton(CHOSEN, t("trail.chosen", chosen)).red().setEnabled(chosen > 0));
            items.add(UItem.asButton(ALL, t("trail.all")).red());
            items.add(UItem.asShadow(t("trail.chatNote")));
            items.add(UItem.asHeader(t("trail.mine")));
            for (int i = 0; i < lines.size(); i++) {
                items.add(UItem.asRoundCheckbox(MESSAGE + i, lines.get(i).text).setChecked(lines.get(i).chosen));
            }
        }
        if (!whole && !loading) {
            items.add(UItem.asButton(MORE, t("trail.more")).accent());
        }
        items.add(UItem.asShadow(loading ? t("mine.searching", lines.size()) : failed ? t("mine.error") : lines.isEmpty() ? t("mine.none") : null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == MORE) {
            load();
        } else if (item.id == ALL) {
            Mine.open(this, dialogId, oldId, this::reload);
        } else if (item.id == CHOSEN) {
            final List<MineJob.Item> now = new ArrayList<>(), old = new ArrayList<>();
            for (Line line : lines) {
                if (line.chosen) {
                    (line.dialogId == dialogId ? now : old).add(line.item);
                }
            }
            Mine.delete(this, dialogId, now, oldId, old, this::reload);
        } else if (item.id >= MESSAGE && item.id - MESSAGE < lines.size()) {
            final Line line = lines.get(item.id - MESSAGE);
            line.chosen = !line.chosen;
            update();
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
