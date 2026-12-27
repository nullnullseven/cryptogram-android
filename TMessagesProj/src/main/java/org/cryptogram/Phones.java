package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class Phones extends UniversalFragment {

    private static final int ADD = 1, MAIN = 2, PENDING = 3, LINKED = 100;

    private static final Map<Long, String> asks = new HashMap<>(), offers = new HashMap<>(), pending = new HashMap<>();
    private static final Set<String> answered = new HashSet<>(), seen = new HashSet<>(), told = new HashSet<>(), closed = new HashSet<>(), seenOffers = new HashSet<>();
    private static final Set<Long> done = new HashSet<>(), working = new HashSet<>();
    private static boolean planned;

    private static final long PATIENCE = 10 * 60_000L;
    private static final int TRIES = 5;
    private static final Map<Integer, Long> waiting = new HashMap<>();
    private static final Map<Long, String[]> confirming = new HashMap<>();
    private static final Set<Long> ready = new HashSet<>(), again = new HashSet<>();
    private static final Map<Long, Long> pressed = new HashMap<>();
    private static final Map<Long, Integer> tries = new HashMap<>();
    private static int ticks;

    private final List<String> names = new ArrayList<>();

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && Groups.crypto(currentAccount) != null && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        look(currentAccount);
        update();
    }

    @Override
    protected CharSequence getTitle() {
        return t("phones.title");
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        GroupCrypto crypto = Groups.crypto(currentAccount);
        if (crypto == null) {
            return;
        }
        boolean main = crypto.isMain();
        names.clear();
        if (isPending(currentAccount, crypto)) {
            items.add(UItem.asButton(PENDING, t("phones.pending")).accent());
            items.add(UItem.asShadow(t("phones.pendingNote")));
        }
        items.add(UItem.asButton(0, t("phones.this"), t(main ? "phones.main" : "phones.second")));
        for (Map.Entry<String, Long> phone : crypto.linkedPhones().entrySet()) {
            items.add(UItem.asButton(LINKED + names.size(), t("phones.linked"), LocaleController.formatDateAudio(phone.getValue(), true)));
            names.add(phone.getKey());
        }
        if (main) {
            if (names.size() < GroupCrypto.MAX_LINKED) {
                items.add(UItem.asButton(ADD, t("phones.add")).accent());
            }
            items.add(UItem.asShadow(t("phones.addNote")));
        } else {
            items.add(UItem.asButton(MAIN, t("phones.makeMain")).red());
            items.add(UItem.asShadow(t("phones.secondNote")));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        GroupCrypto crypto = Groups.crypto(currentAccount);
        if (getParentActivity() == null || crypto == null) {
            return;
        }
        if (item.id == PENDING) {
            String ask = pending.get(me(currentAccount));
            if (!isPending(currentAccount, crypto)) {
                update();
            } else {
                question(this, currentAccount, crypto, ask);
            }
        } else if (item.id == ADD) {
            add(crypto);
        } else if (item.id == MAIN) {
            showDialog(new AlertDialog.Builder(getParentActivity())
                    .setTitle(t("phones.makeMain"))
                    .setMessage(t("phones.secondNote"))
                    .setPositiveButton(t("phones.makeMain"), (d, w) -> {
                        crypto.becomeMain();
                        wantLocked(currentAccount, crypto);
                        update();
                        work(currentAccount);
                        look(currentAccount);
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
        } else if (item.id >= LINKED && item.id - LINKED < names.size()) {
            String name = names.get(item.id - LINKED);
            showDialog(new AlertDialog.Builder(getParentActivity())
                    .setTitle(t("phones.offTitle"))
                    .setMessage(t("phones.offText"))
                    .setPositiveButton(t("phones.off"), (d, w) -> {
                        String drop = crypto.drop(name, Groups.now(currentAccount));
                        update();
                        if (drop != null) {
                            Groups.sendService(currentAccount, me(currentAccount), drop, error -> {});
                            work(currentAccount);
                        }
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
        }
    }

    private void add(GroupCrypto crypto) {
        if (!crypto.linkedPhones().isEmpty()) {
            message(this, t("phones.add"), t("phones.howText"));
            return;
        }
        if (!crypto.joinedAnywhere()) {
            start(this, currentAccount);
            return;
        }
        showDialog(new AlertDialog.Builder(getParentActivity())
                .setTitle(t("phones.whichTitle"))
                .setMessage(t("phones.whichText"))
                .setPositiveButton(t("phones.whichMain"), (d, w) -> AndroidUtilities.runOnUIThread(() -> message(this, t("phones.add"), t("phones.howText")), 250))
                .setNegativeButton(t("phones.whichNew"), (d, w) -> AndroidUtilities.runOnUIThread(() -> start(this, currentAccount), 250))
                .create());
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private static boolean isPending(int account, GroupCrypto crypto) {
        String ask = pending.get(me(account));
        return ask != null && crypto.isAsk(ask, Groups.now(account));
    }

    private static void forget(int account, String ask) {
        closed.add(ask);
        if (ask.equals(pending.get(me(account)))) {
            pending.remove(me(account));
        }
        refresh();
    }

    private static void refresh() {
        BaseFragment screen = LaunchActivity.getSafeLastFragment();
        if (screen instanceof Phones) {
            ((Phones) screen).update();
        }
    }

    private static String waitText() {
        return t("phones.waitText") + "\n\n" + t("phones.waitPath", LocaleController.getString(R.string.Settings),
                LocaleController.getString(R.string.SettingsPrivacySecurity), t("copy.title"), t("phones.title"));
    }

    private static long me(int account) {
        return UserConfig.getInstance(account).getClientUserId();
    }

    static void choose(BaseFragment screen, int account, Runnable onlyThis, Runnable cancelled) {
        AndroidUtilities.runOnUIThread(() -> {
            boolean[] chosen = new boolean[1];
            GroupCrypto crypto = Groups.crypto(account);
            if (crypto == null || screen.getParentActivity() == null || Duress.covered() || screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                    .setTitle(t("phones.choiceTitle"))
                    .setMessage(t("phones.choiceText"))
                    .setPositiveButton(t("phones.add"), (d, w) -> AndroidUtilities.runOnUIThread(() -> start(screen, account), 250))
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .setNeutralButton(t("phones.onlyThis"), (d, w) -> {
                        chosen[0] = true;
                        crypto.setFlag("alone", true);
                        onlyThis.run();
                    })
                    .create(), d -> {
                        if (!chosen[0]) {
                            cancelled.run();
                        }
                    }) == null) {
                cancelled.run();
            }
        }, 250);
    }

    static void start(BaseFragment screen, int account) {
        GroupCrypto crypto = Groups.crypto(account);
        if (crypto == null || !crypto.isMain() || Duress.isActive()) {
            return;
        }
        if (screen instanceof ChatActivity) {
            pressed.put(me(account), ((ChatActivity) screen).getDialogId());
        } else {
            pressed.remove(me(account));
        }
        ready.remove(me(account));
        offers.remove(me(account));
        confirming.remove(me(account));
        Groups.sendService(account, me(account), crypto.askLink(Groups.now(account)), error -> {
            if (error != null) {
                Groups.toast(error);
            } else {
                message(screen, t("phones.waitTitle"), waitText());
                waitFor(account);
            }
        });
    }

    private static boolean isWaiting(int account) {
        Long until = waiting.get(account);
        return until != null && until > android.os.SystemClock.elapsedRealtime() && me(account) != 0;
    }

    private static void waitFor(int account) {
        waiting.put(account, android.os.SystemClock.elapsedRealtime() + PATIENCE);
        show();
    }

    public static void onReturn() {
        AndroidUtilities.runOnUIThread(() -> {
            lookIfWaiting();
            show();
        });
    }

    private static void lookIfWaiting() {
        for (int account : new ArrayList<>(waiting.keySet())) {
            if (isWaiting(account)) {
                look(account);
            } else {
                waiting.remove(account);
            }
        }
    }

    static void message(BaseFragment screen, String title, String text) {
        if (screen == null || screen.getParentActivity() == null || Duress.covered()) {
            return;
        }
        screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                .setTitle(title)
                .setMessage(text)
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    static void onMessage(int account, String text) {
        GroupCrypto crypto = Groups.crypto(account);
        if (crypto == null) {
            return;
        }
        long now = Groups.now(account);
        int step = GroupCrypto.linkStep(text);
        if (step == 1 && crypto.isAsk(text, now)) {
            AndroidUtilities.runOnUIThread(() -> {
                seen.add(text);
                if (!closed.contains(text) && !text.equals(pending.put(me(account), text))) {
                    refresh();
                }
                if (!answered.contains(text)) {
                    asks.put(me(account), text);
                    show();
                }
            });
        } else if (step == 1 && crypto.isAskForMain(text, now)) {
            AndroidUtilities.runOnUIThread(() -> {
                if (!told.contains(text)) {
                    asks.put(me(account), text);
                    show();
                }
            });
        } else if (step == 2 && crypto.offerCode(text) != null) {
            AndroidUtilities.runOnUIThread(() -> {
                seenOffers.add(text);
                if (!answered.contains(text)) {
                    offers.put(me(account), text);
                    show();
                }
            });
        } else if (step == 4) {
            AndroidUtilities.runOnUIThread(() -> {
                String[] pair = confirming.get(me(account));
                if (pair != null && crypto.isReady(text, pair[0], pair[1], now)) {
                    ready.add(me(account));
                    show();
                }
            });
        } else if (step == 3) {
            finished(account, crypto, crypto.finishLink(text));
        }
    }

    static void show() {
        if (planned || asks.isEmpty() && offers.isEmpty() && done.isEmpty() && ready.isEmpty() && waiting.isEmpty()) {
            return;
        }
        planned = true;
        AndroidUtilities.runOnUIThread(() -> {
            planned = false;
            if (ApplicationLoader.mainInterfacePaused) {
                return;
            }
            if (++ticks % 2 == 0) {
                lookIfWaiting();
            }
            BaseFragment screen = Duress.covered() ? null : LaunchActivity.getSafeLastFragment();
            if (screen != null && screen.getParentActivity() != null && (screen.getVisibleDialog() == null || !onlyAsk(me(screen.getCurrentAccount())))) {
                show(screen, screen.getCurrentAccount());
            }
            show();
        }, 1500);
    }

    private static boolean onlyAsk(long me) {
        return asks.containsKey(me) && !confirming.containsKey(me) && !ready.contains(me) && !offers.containsKey(me) && !done.contains(me);
    }

    private static void show(BaseFragment screen, int account) {
        GroupCrypto crypto = Groups.crypto(account);
        long me = me(account);
        if (crypto == null) {
            return;
        }
        if (done.contains(me)) {
            if (screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                    .setTitle(t("phones.doneTitle"))
                    .setMessage(t("phones.doneText"))
                    .setPositiveButton(LocaleController.getString(R.string.OK), null)
                    .setNeutralButton(t("copy.title"), (d, w) -> screen.presentFragment(new BackupActivity()))
                    .create()) != null) {
                done.remove(me);
            }
            return;
        }
        String offer = offers.get(me), ask = asks.get(me);
        if (offer != null) {
            String code = crypto.offerCode(offer);
            if (code == null) {
                offers.remove(me);
            } else if (showCode(screen, code, () -> {
                List<Long> chats = crypto.acceptOffer(offer);
                if (chats == null) {
                    Groups.toast(t("phones.waitTitle"));
                }
                finished(account, crypto, chats);
            })) {
                offers.remove(me);
                answered.addAll(seenOffers);
                sendReady(account, crypto.ready(offer));
            }
            return;
        }
        if (ready.contains(me)) {
            String[] pair = confirming.get(me);
            String same = pair == null ? null : crypto.askCode(pair[0], Groups.now(account));
            if (same == null || showCode(screen, same, () -> AndroidUtilities.runOnUIThread(() -> BackupActivity.askPasscode(screen, () -> approve(account, crypto, pair[0])), 250))) {
                ready.remove(me);
                confirming.remove(me);
                waiting.remove(account);
            }
            return;
        }
        if (ask == null) {
            return;
        }
        long now = Groups.now(account);
        if (crypto.isAskForMain(ask, now)) {
            if (screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                    .setTitle(t("phones.askTitle"))
                    .setMessage(t("phones.secondNote"))
                    .setPositiveButton(t("phones.title"), (d, w) -> screen.presentFragment(new Phones()))
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create()) != null) {
                asks.remove(me);
                told.add(ask);
            }
            return;
        }
        if (!crypto.isAsk(ask, now)) {
            asks.remove(me);
            return;
        }
        question(screen, account, crypto, ask);
    }

    private static void question(BaseFragment screen, int account, GroupCrypto crypto, String ask) {
        if (screen.showDialog(new AlertDialog.Builder(screen.getParentActivity())
                .setTitle(t("phones.askTitle"))
                .setMessage(t("phones.askText"))
                .setPositiveButton(t("phones.compare"), (d, w) -> AndroidUtilities.runOnUIThread(() -> compare(screen, account, crypto, ask), 250))
                .setNegativeButton(t("phones.notMe"), (d, w) -> {
                    forget(account, ask);
                    clean(account);
                    AndroidUtilities.runOnUIThread(() -> message(screen, t("phones.notMe"), t("phones.notMeText")), 250);
                })
                .create()) != null) {
            asks.remove(me(account));
            answered.addAll(seen);
            confirming.remove(me(account));
            ready.remove(me(account));
        }
    }

    private static void compare(BaseFragment screen, int account, GroupCrypto crypto, String ask) {
        long now = Groups.now(account);
        if (!crypto.hasRoomFor(ask, now)) {
            message(screen, t("phones.title"), t("phones.full"));
            return;
        }
        String offer = crypto.offer(ask, now);
        if (offer == null || screen.getParentActivity() == null) {
            return;
        }
        ready.remove(me(account));
        confirming.put(me(account), new String[]{ask, offer});
        Groups.sendService(account, me(account), offer, error -> {
            if (error != null) {
                confirming.remove(me(account));
                Groups.toast(error);
                return;
            }
            if (!confirming.containsKey(me(account))) {
                return;
            }
            waitFor(account);
            String code = crypto.askCode(ask, Groups.now(account));
            if (code != null && screen.getParentActivity() != null && !Duress.covered() && !ready.contains(me(account))) {
                AlertDialog dialog = new AlertDialog.Builder(screen.getParentActivity())
                        .setTitle(t("phones.readyTitle"))
                        .setMessage(Groups.pretty(code) + "\n\n" + t("phones.readyText", t("lock.match")))
                        .setNegativeButton(LocaleController.getString(R.string.Cancel), (d, w) -> {
                            confirming.remove(me(account));
                            ready.remove(me(account));
                            waiting.remove(account);
                        })
                        .create();
                if (screen.showDialog(dialog) != null) {
                    dialog.setCanceledOnTouchOutside(false);
                }
            }
        });
    }

    private static void sendReady(int account, String text) {
        if (text == null) {
            return;
        }
        Groups.sendService(account, me(account), text, error -> {
            if (error != null && isWaiting(account)) {
                AndroidUtilities.runOnUIThread(() -> sendReady(account, text), 3000);
            }
        });
    }

    private static void approve(int account, GroupCrypto crypto, String ask) {
        if (Duress.isActive()) {
            return;
        }
        List<Long> chats = Groups.lockedChats(account);
        chats.remove(me(account));
        String answer;
        try {
            answer = crypto.approve(ask, chats, Groups.now(account));
        } catch (Throwable e) {
            org.telegram.messenger.FileLog.e(e);
            answer = null;
        }
        if (answer == null) {
            Groups.toast(t("key.prepare"));
            return;
        }
        Groups.sendService(account, me(account), answer, problem -> {
            Groups.toast(problem == null ? t("phones.doneTitle") : problem);
            if (problem == null) {
                AndroidUtilities.runOnUIThread(() -> forget(account, ask));
                for (long dialogId : chats) {
                    if (crypto.replaced(dialogId)) {
                        crypto.want(dialogId, true);
                    }
                }
                work(account);
            }
        });
    }

    private static boolean showCode(BaseFragment screen, String code, Runnable same) {
        if (screen.getParentActivity() == null || Duress.covered()) {
            return false;
        }
        AlertDialog dialog = new AlertDialog.Builder(screen.getParentActivity())
                .setTitle(t("phones.codeTitle"))
                .setMessage(Groups.pretty(code) + "\n\n" + t("phones.codeText"))
                .setPositiveButton(t("lock.match"), (d, w) -> same.run())
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        if (screen.showDialog(dialog) == null) {
            return false;
        }
        dialog.setCanceledOnTouchOutside(false);
        return true;
    }

    private static void finished(int account, GroupCrypto crypto, List<Long> chats) {
        if (chats == null) {
            return;
        }
        Groups.forgetShown();
        for (long dialogId : chats) {
            Groups.closeLock(account, dialogId);
        }
        AndroidUtilities.runOnUIThread(() -> {
            Long first = pressed.get(me(account));
            if (first != null) {
                Groups.closeLock(account, first);
            }
            wantLocked(account, crypto);
            tries.remove(me(account));
            waiting.remove(account);
            BaseFragment screen = LaunchActivity.getSafeLastFragment();
            if (screen instanceof ChatActivity && screen.getCurrentAccount() == account && !Duress.covered()
                    && Groups.isLocked(account, ((ChatActivity) screen).getDialogId()) && !Groups.isSafe(account, ((ChatActivity) screen).getDialogId())) {
                Groups.reopen((ChatActivity) screen);
            }
            done.add(me(account));
            show();
            clean(account);
            work(account);
        });
    }

    private static void wantLocked(int account, GroupCrypto crypto) {
        for (long dialogId : Groups.lockedChats(account)) {
            if (dialogId != me(account)) {
                crypto.want(dialogId, true);
            }
        }
    }

    private static void history(int account, java.util.function.Consumer<List<TLRPC.Message>> consumer) {
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = MessagesController.getInstance(account).getInputPeer(me(account));
        req.limit = 50;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (response instanceof TLRPC.messages_Messages) {
                consumer.accept(((TLRPC.messages_Messages) response).messages);
            }
        });
    }

    static void look(int account) {
        history(account, messages -> {
            for (int i = messages.size() - 1; i >= 0; i--) {
                TLRPC.Message message = messages.get(i);
                if (Groups.isOurs(message) && message.fwd_from == null) {
                    if (GroupCrypto.linkStep(message.message) != 0) {
                        onMessage(account, message.message);
                    } else if (!GroupCrypto.isMessage(message.message)) {
                        Groups.show(account, message);
                    }
                }
            }
        });
    }

    private static void clean(int account) {
        history(account, messages -> {
            ArrayList<Integer> ids = new ArrayList<>();
            for (TLRPC.Message message : messages) {
                if (Groups.isOurs(message) && GroupCrypto.linkStep(message.message) != 0) {
                    ids.add(message.id);
                }
            }
            if (!ids.isEmpty()) {
                AndroidUtilities.runOnUIThread(() -> MessagesController.getInstance(account).deleteMessages(ids, null, null, me(account), 0, true, 0));
            }
        });
    }

    static void work(int account) {
        GroupCrypto crypto = Groups.crypto(account);
        long me = me(account);
        if (crypto == null) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (!working.add(me)) {
                again.add(me);
                return;
            }
            Set<Long> chats = new LinkedHashSet<>(crypto.chatsToDrop());
            chats.addAll(crypto.chatsToJoin());
            List<Long> order = new ArrayList<>(chats);
            Long first = pressed.remove(me);
            if (first != null && order.remove(first)) {
                order.add(0, first);
            }
            next(account, crypto, order, () -> {
                working.remove(me);
                if (again.remove(me)) {
                    work(account);
                    return;
                }
                boolean left = false;
                for (long dialogId : crypto.chatsToJoin()) {
                    left |= Groups.available(account, dialogId);
                }
                Integer done = tries.get(me);
                if (left && (done == null || done < TRIES)) {
                    tries.put(me, done == null ? 1 : done + 1);
                    AndroidUtilities.runOnUIThread(() -> work(account), 20_000);
                }
            });
        });
    }

    private static void next(int account, GroupCrypto crypto, List<Long> chats, Runnable end) {
        if (chats.isEmpty()) {
            end.run();
            return;
        }
        long dialogId = chats.remove(0);
        Runnable go = () -> AndroidUtilities.runOnUIThread(() -> next(account, crypto, chats, end), 1500);
        loaded(account, dialogId, () -> {
            if (dialogId == me(account) || !Groups.available(account, dialogId)) {
                next(account, crypto, chats, end);
                return;
            }
            sendDrops(account, crypto, dialogId, crypto.drops(dialogId), error -> {
                if (error != null || !crypto.chatsToJoin().contains(dialogId)) {
                    go.run();
                } else if (!Groups.isLocked(account, dialogId)) {
                    crypto.want(dialogId, false);
                    go.run();
                } else {
                    Groups.connect(account, dialogId, problem -> {
                        if (problem != null) {
                            crypto.want(dialogId, true);
                        }
                        go.run();
                    });
                }
            });
        });
    }

    private static void sendDrops(int account, GroupCrypto crypto, long dialogId, List<GroupCrypto.Outgoing> drops, Groups.Callback callback) {
        if (drops.isEmpty()) {
            callback.done(null);
            return;
        }
        GroupCrypto.Outgoing drop = drops.remove(0);
        Groups.sendService(account, dialogId, drop.text, error -> {
            if (error != null) {
                callback.done(error);
                return;
            }
            crypto.delivered(dialogId, drop);
            sendDrops(account, crypto, dialogId, drops, callback);
        });
    }

    private static void loaded(int account, long dialogId, Runnable then) {
        MessagesController controller = MessagesController.getInstance(account);
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            TLRPC.Chat chat = dialogId > 0 || controller.getChat(-dialogId) != null ? null : storage.getChat(-dialogId);
            TLRPC.User user = dialogId < 0 || controller.getUser(dialogId) != null ? null : storage.getUser(dialogId);
            AndroidUtilities.runOnUIThread(() -> {
                if (chat != null) {
                    controller.putChat(chat, true);
                }
                if (user != null) {
                    controller.putUser(user, true);
                }
                then.run();
            });
        });
    }
}
