package org.cryptogram;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;

final class TrailJob {

    static final class Found {
        final long id;
        final int count, date;

        Found(long id, int count, int date) {
            this.id = id;
            this.count = count;
            this.date = date;
        }
    }

    interface Answer {
        void done(Found found);
    }

    interface Net {
        void ask(long id, Answer answer);
    }

    final List<Found> found = new ArrayList<>();
    private final List<Long> ids;
    private final LongPredicate allowed;
    private final Net net;
    private final Runnable changed;
    private int next, failed;
    private boolean stopped;

    TrailJob(List<Long> ids, LongPredicate allowed, Net net, Runnable changed) {
        this.ids = new ArrayList<>(ids);
        this.allowed = allowed;
        this.net = net;
        this.changed = changed;
    }

    int all() {
        return ids.size();
    }

    int passed() {
        return next;
    }

    int failed() {
        return failed;
    }

    boolean isOver() {
        return stopped || next >= ids.size();
    }

    void stop() {
        stopped = true;
    }

    void replace(Found one) {
        found.removeIf(other -> other.id == one.id);
        if (one.count > 0) {
            int place = 0;
            while (place < found.size() && found.get(place).date >= one.date) {
                place++;
            }
            found.add(place, one);
        }
    }

    void start() {
        while (!isOver() && !allowed.test(ids.get(next))) {
            ids.remove(next);
        }
        if (isOver()) {
            changed.run();
            return;
        }
        net.ask(ids.get(next), one -> {
            if (stopped) {
                return;
            }
            next++;
            if (one == null) {
                failed++;
            } else {
                replace(one);
            }
            if (!isOver()) {
                changed.run();
            }
            start();
        });
    }
}
