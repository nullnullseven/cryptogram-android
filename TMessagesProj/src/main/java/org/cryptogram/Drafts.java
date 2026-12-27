package org.cryptogram;

import org.telegram.tgnet.TLRPC;

import java.util.HashSet;

public final class Drafts {

    private static final HashSet<String> onlyHere = new HashSet<>();

    private Drafts() {
    }

    public static synchronized TLRPC.DraftMessage forServer(int account, long dialogId, long threadId, TLRPC.DraftMessage previous, TLRPC.DraftMessage draft) {
        final String key = account + "/" + dialogId + "/" + threadId;
        if (!Extras.draftsHere()) {
            onlyHere.remove(key);
            return draft;
        }
        final boolean empty = draft instanceof TLRPC.TL_draftMessageEmpty;
        if (empty ? onlyHere.remove(key) : !onlyHere.add(key)) {
            return null;
        }
        final boolean monoForum = draft.reply_to != null && draft.reply_to.monoforum_peer_id != null;
        if (!empty && (previous == null || threadId != 0 && !monoForum)) {
            return null;
        }
        final TLRPC.DraftMessage nothing = new TLRPC.TL_draftMessageEmpty();
        nothing.message = "";
        if (monoForum) {
            nothing.reply_to = new TLRPC.TL_inputReplyToMonoForum();
            nothing.reply_to.monoforum_peer_id = draft.reply_to.monoforum_peer_id;
        }
        return nothing;
    }
}
