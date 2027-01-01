package org.cryptogram;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class MineJob {

    static final int PART = 100;
    private static final int MAX_FAILS = 3;

    static final class Item {
        final int id, date;
        final boolean mine;
        final String secret;

        Item(int id, int date, boolean mine, String secret) {
            this.id = id;
            this.date = date;
            this.mine = mine;
            this.secret = secret;
        }
    }

    interface Pages {
        void done(List<Item> items);
    }

    interface Alive {
        void done(List<Integer> ids);
    }

    interface Answer {
        void done(boolean ok);
    }

    interface Net {
        void page(int before, Pages pages);
        void delete(ArrayList<Integer> ids, Answer answer);
        void alive(ArrayList<Integer> ids, Alive alive);
        void forget(ArrayList<Integer> ids, ArrayList<String> secrets);
    }

    interface Watcher {
        void found(int count);
        void counted(boolean whole);
        void deleted(int count, int all);
        void finished(boolean whole);
    }

    private final Net net;
    private final Watcher watcher;
    private final int until;
    private final TreeMap<Integer, Item> items = new TreeMap<>();
    private final Map<Integer, Boolean> tried = new HashMap<>();
    private boolean stopped, confirmed;
    private int deleted, left, fails;

    MineJob(Net net, int until, Watcher watcher) {
        this.net = net;
        this.until = until;
        this.watcher = watcher;
    }

    int count() {
        return items.size();
    }

    int deleted() {
        return deleted;
    }

    int left() {
        return left;
    }

    int firstDate() {
        int date = Integer.MAX_VALUE;
        for (Item item : items.values()) {
            date = Math.min(date, item.date);
        }
        return date;
    }

    int lastDate() {
        int date = 0;
        for (Item item : items.values()) {
            date = Math.max(date, item.date);
        }
        return date;
    }

    void stop() {
        stopped = true;
    }

    boolean isRunning() {
        return confirmed;
    }

    void choose(List<Item> chosen) {
        for (Item item : chosen) {
            if (item.id > 0 && item.mine && item.date <= until) {
                items.put(item.id, item);
            }
        }
    }

    void find() {
        page(0);
    }

    private void page(int before) {
        net.page(before, page -> {
            if (stopped || confirmed) {
                return;
            }
            if (page == null) {
                watcher.counted(false);
                return;
            }
            int least = Integer.MAX_VALUE;
            for (Item item : page) {
                if (item.id <= 0) {
                    continue;
                }
                least = Math.min(least, item.id);
                if (item.mine && item.date <= until) {
                    items.put(item.id, item);
                }
            }
            watcher.found(items.size());
            if (least == Integer.MAX_VALUE || before != 0 && least >= before) {
                watcher.counted(true);
            } else {
                page(least);
            }
        });
    }

    void delete() {
        if (confirmed || stopped) {
            return;
        }
        confirmed = true;
        next();
    }

    private void next() {
        final ArrayList<Integer> ids = new ArrayList<>();
        for (Integer id : items.descendingKeySet()) {
            if (!tried.containsKey(id)) {
                ids.add(id);
                if (ids.size() == PART) {
                    break;
                }
            }
        }
        if (stopped || ids.isEmpty() || fails >= MAX_FAILS) {
            left = items.size() - deleted;
            watcher.finished(!stopped && ids.isEmpty() && left == 0);
            return;
        }
        for (Integer id : ids) {
            tried.put(id, true);
        }
        net.delete(new ArrayList<>(ids), ok -> net.alive(new ArrayList<>(ids), alive -> {
            final ArrayList<Integer> gone = new ArrayList<>();
            final ArrayList<String> secrets = new ArrayList<>();
            if (alive != null) {
                for (Integer id : ids) {
                    if (!alive.contains(id)) {
                        gone.add(id);
                        final String secret = items.get(id).secret;
                        if (secret != null) {
                            secrets.add(secret);
                        }
                    }
                }
            }
            fails = gone.isEmpty() ? fails + 1 : 0;
            deleted += gone.size();
            if (!gone.isEmpty()) {
                net.forget(gone, secrets);
            }
            watcher.deleted(deleted, items.size());
            next();
        }));
    }
}
