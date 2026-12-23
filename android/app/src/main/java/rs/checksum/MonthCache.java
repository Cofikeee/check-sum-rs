package rs.checksum;

import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

/** Main-thread cache. A request can finish after a jump, a purchase or a logout. */
final class MonthCache<T> {
    private static final long FRESH_MS = 30_000;
    private final Map<YearMonth, T> data = new HashMap<>();
    private final Map<YearMonth, Long> readAt = new HashMap<>();
    static final class Ticket {
        volatile boolean cancelled;
    }

    private final Map<YearMonth, Ticket> requests = new HashMap<>();

    T get(YearMonth month) { return data.get(month); }

    boolean fresh(YearMonth month, long now) {
        Long loaded = readAt.get(month);
        return loaded != null && now - loaded < FRESH_MS;
    }

    void centerOn(YearMonth center) {
        data.keySet().removeIf(m -> Math.abs(ChronoUnit.MONTHS.between(m, center)) > 3);
        readAt.keySet().retainAll(data.keySet());
        requests.entrySet().removeIf(entry -> {
            if (Math.abs(ChronoUnit.MONTHS.between(entry.getKey(), center)) <= 1) return false;
            entry.getValue().cancelled = true;
            return true;
        });
    }

    Ticket begin(YearMonth month) { return begin(month, false); }

    Ticket begin(YearMonth month, boolean replace) {
        Ticket previous = requests.get(month);
        if (previous != null) {
            if (!replace) return null;
            previous.cancelled = true;
        }
        Ticket ticket = new Ticket();
        requests.put(month, ticket);
        return ticket;
    }

    boolean finish(YearMonth month, Ticket ticket) {
        return requests.remove(month, ticket);
    }

    void put(YearMonth month, T value, long now) {
        Ticket previous = requests.remove(month);
        if (previous != null) previous.cancelled = true;
        data.put(month, value);
        readAt.put(month, now);
    }

    void cancelRequests() {
        for (Ticket ticket : requests.values()) ticket.cancelled = true;
        requests.clear();
    }

    void invalidate() {
        cancelRequests();
        readAt.clear();
    }

    void clear() {
        invalidate();
        data.clear();
    }
}
