package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.os.Bundle;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.ProfileActivity;
import org.telegram.ui.SessionsActivity;

import java.util.ArrayList;

public class Trail extends UniversalFragment {

    private static final int FIND = 1, STOP = 2, PHOTOS = 3, SITES = 4, GROUP = 100;
    private static final int STEP = 300, PATIENCE = 200;

    private TrailJob job;
    private boolean listing, closed, partial;
    private int photos = -1, sites = -1;
    private long visited;

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        closed = true;
        stop();
        super.onFragmentDestroy();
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
        final TLRPC.TL_photos_getUserPhotos pictures = new TLRPC.TL_photos_getUserPhotos();
        pictures.user_id = getMessagesController().getInputUser(getUserConfig().getClientUserId());
        pictures.limit = 1;
        ask(pictures, answer -> photos = answer instanceof TLRPC.photos_Photos ? Math.max(((TLRPC.photos_Photos) answer).count, ((TLRPC.photos_Photos) answer).photos.size()) : -1);
        ask(new TL_account.getWebAuthorizations(), answer -> sites = answer instanceof TL_account.webAuthorizations ? ((TL_account.webAuthorizations) answer).authorizations.size() : -1);
        final long id = visited;
        final TrailJob now = job;
        visited = 0;
        if (id != 0 && now != null && allowed(id)) {
            count(id, one -> {
                if (one != null) {
                    now.replace(one);
                    update();
                }
            });
        }
        update();
    }

    private void ask(TLObject request, Utilities.Callback<TLObject> done) {
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            done.run(error == null ? response : null);
            update();
        }));
    }

    private void update() {
        if (!closed && listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void stop() {
        listing = false;
        if (job != null) {
            job.stop();
        }
    }

    private void find() {
        stop();
        job = null;
        listing = true;
        gather(0);
        update();
    }

    private void gather(int tries) {
        if (!listing || closed || Duress.isActive()) {
            return;
        }
        final MessagesController messages = getMessagesController();
        boolean whole = true;
        for (int folder = 0; folder < 2; folder++) {
            if (!messages.isDialogsEndReached(folder) || !messages.isServerDialogsEndReached(folder)) {
                whole = false;
                if (!messages.isLoadingDialogs(folder)) {
                    messages.loadDialogs(folder, -1, 100, !messages.isDialogsEndReached(folder));
                }
            }
        }
        if (!whole && tries < PATIENCE) {
            AndroidUtilities.runOnUIThread(() -> gather(tries + 1), STEP);
            return;
        }
        listing = false;
        partial = !whole;
        final ArrayList<Long> ids = new ArrayList<>();
        for (TLRPC.Dialog dialog : new ArrayList<>(messages.getAllDialogs())) {
            if (dialog != null && dialog.id < 0 && allowed(dialog.id) && !ids.contains(dialog.id)) {
                ids.add(dialog.id);
            }
        }
        job = new TrailJob(ids, this::allowed, this::count, this::update);
        job.start();
    }

    private boolean allowed(long dialogId) {
        return !Duress.isActive() && !Hidden.hides(currentAccount, dialogId) && Mine.available(currentAccount, dialogId, null, getMessagesController().getChat(-dialogId));
    }

    private void count(long dialogId, TrailJob.Answer answer) {
        search(dialogId, one -> {
            final long old = before(dialogId);
            if (one == null || old == 0) {
                answer.done(one);
                return;
            }
            search(old, other -> answer.done(other == null ? null : new TrailJob.Found(dialogId, one.count + other.count, Math.max(one.date, other.date))));
        });
    }

    private long before(long dialogId) {
        for (TLRPC.Chat chat : getMessagesController().getChats().values()) {
            if (chat.migrated_to != null && chat.migrated_to.channel_id == -dialogId) {
                return -chat.id;
            }
        }
        return 0;
    }

    private void search(long dialogId, TrailJob.Answer answer) {
        final TLRPC.TL_messages_search search = new TLRPC.TL_messages_search();
        search.peer = getMessagesController().getInputPeer(dialogId);
        search.q = "";
        search.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        search.from_id = MessagesController.getInputPeer(getUserConfig().getCurrentUser());
        search.flags |= 1;
        search.limit = 1;
        getConnectionsManager().sendRequest(search, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.messages_Messages)) {
                answer.done(null);
                return;
            }
            final TLRPC.messages_Messages page = (TLRPC.messages_Messages) response;
            answer.done(new TrailJob.Found(dialogId, Math.max(page.count, page.messages.size()), page.messages.isEmpty() ? 0 : page.messages.get(0).date));
        }, 250));
    }

    @Override
    protected CharSequence getTitle() {
        return t("trail.title");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (Duress.isActive()) {
            return;
        }
        final boolean works = listing || job != null && !job.isOver();
        items.add(UItem.asButton(works ? STOP : FIND, t(works ? "mine.stop" : "trail.find")).accent());
        items.add(UItem.asShadow(listing ? t("trail.listing") : works ? t("trail.searching", job.passed(), job.all()) : t("trail.note")));
        if (job != null) {
            final ArrayList<UItem> rows = new ArrayList<>();
            for (int i = 0; i < job.found.size(); i++) {
                final TrailJob.Found one = job.found.get(i);
                if (allowed(one.id)) {
                    rows.add(UItem.asButton(GROUP + i, getMessagesController().getChat(-one.id).title, one.count + (one.date == 0 ? "" : " · " + LocaleController.formatDateChat(one.date, true))));
                }
            }
            if (!rows.isEmpty()) {
                items.add(UItem.asHeader(t("trail.groups")));
                items.addAll(rows);
            }
            if (!rows.isEmpty() || !works) {
                items.add(UItem.asShadow((rows.isEmpty() ? t("trail.none") : t("trail.groupsNote")) + (partial ? "\n\n⚠️ " + t("trail.partial") : "") + (job.failed() > 0 ? "\n\n⚠️ " + t("trail.failed", job.failed()) : "")));
            }
        }
        items.add(UItem.asHeader(t("trail.also")));
        items.add(UItem.asButton(PHOTOS, t("trail.photos"), photos < 0 ? "…" : String.valueOf(photos)));
        items.add(UItem.asButton(SITES, t("trail.sites"), sites < 0 ? "…" : String.valueOf(sites)));
        items.add(UItem.asShadow(t("trail.rest")));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == FIND) {
            find();
        } else if (item.id == STOP) {
            stop();
            update();
        } else if (item.id == PHOTOS) {
            final Bundle args = new Bundle();
            args.putLong("user_id", getUserConfig().getClientUserId());
            presentFragment(new ProfileActivity(args));
        } else if (item.id == SITES) {
            presentFragment(new SessionsActivity(SessionsActivity.TYPE_WEB_SESSIONS));
        } else if (job != null && item.id >= GROUP && item.id - GROUP < job.found.size()) {
            final long id = job.found.get(item.id - GROUP).id;
            if (allowed(id)) {
                visited = id;
                presentFragment(TrailChat.of(id, before(id)));
            }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
