package rs.checksum;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import rs.checksum.PriceCatalogue.Item;
import rs.checksum.PriceCatalogue.Point;

/** Index the complete catalogue, independent of search, shop and 90-day filters. */
final class PriceLinks {
    record Line(boolean manual, long receiptId, long itemId) {}
    private record Id(boolean manual, long receiptId) {}
    record Receipt(Line line, LocalDate date, String shop, BigDecimal total) {}

    record Selection(Item item, Point point) {}

    private final Map<Line, Selection> byLine = new HashMap<>();
    private final Map<String, String> groups = new HashMap<>();
    private final Map<String, Map<Id, Receipt>> byGroup = new HashMap<>();

    void add(Item item, String group, Line line, Point point, BigDecimal total) {
        if (group.isEmpty() || line.receiptId() <= 0 || line.itemId() <= 0 || total == null) return;
        byLine.put(line, new Selection(item, point));
        groups.put(item.key(), group);
        Map<Id, Receipt> receipts = byGroup.computeIfAbsent(group, ignored -> new HashMap<>());
        Id id = new Id(line.manual(), line.receiptId());
        // The till may print multiple lines for the same product (e.g. a discount).
        receipts.merge(id, new Receipt(line, point.date(), item.shop(), total),
                (a, b) -> new Receipt(a.line(), a.date(), a.shop(), a.total().add(b.total())));
    }

    Selection find(Line line) { return byLine.get(line); }

    int count(Item item) {
        Map<Id, Receipt> receipts = byGroup.get(groups.get(item.key()));
        return receipts == null ? 0 : receipts.size();
    }

    List<Receipt> receipts(Item item) {
        Map<Id, Receipt> receipts = byGroup.get(groups.get(item.key()));
        List<Receipt> result = new ArrayList<>();
        if (receipts != null) result.addAll(receipts.values());
        result.sort(Comparator.comparing(Receipt::date)
                .thenComparingLong(r -> r.line().receiptId()).reversed()
                .thenComparing(r -> r.line().manual()));
        return result;
    }
}
