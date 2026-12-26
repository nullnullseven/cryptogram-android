package org.cryptogram;

import org.telegram.tgnet.TLRPC;

import java.util.HashSet;

/** Text that is written but not sent stays on this phone: Telegram uploads it to show it on the user's other devices. */
public final class Drafts {

    /** Drafts of which the server has no copy, as far as is known since the app was started. */
    private static final HashSet<String> onlyHere = new HashSet<>();

    private Drafts() {
    }

    /**
     * What may be sent to the server instead of the draft; null for nothing. An older copy that may lie there is replaced
     * with an empty one: otherwise it would stay there and come back over the newer text.
     */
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
        if (!empty && (previous == null || threadId != 0 && !monoForum)) { // the topic of a group cannot be named without a message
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
