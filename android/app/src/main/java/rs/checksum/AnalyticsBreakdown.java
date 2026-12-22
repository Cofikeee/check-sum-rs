package rs.checksum;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Both trees use the same money values, including receipt-level discounts. */
final class AnalyticsBreakdown {
    static final String ADJUSTMENT = "Разница с итогом чека";
    static final int TOP = 5;

    static final class Group {
        final String name;
        BigDecimal amount = BigDecimal.ZERO;
        private final Map<String, Group> children = new LinkedHashMap<>();

        Group(String name) { this.name = name; }

        void add(BigDecimal value, String... labels) {
            Group node = this;
            node.amount = node.amount.add(value);
            for (String label : labels) {
                node = node.children.computeIfAbsent(label, Group::new);
                node.amount = node.amount.add(value);
            }
        }

        List<Group> rows() {
            List<Group> result = new ArrayList<>(children.values());
            result.sort(Comparator.comparing((Group group) -> group.amount).reversed()
                    .thenComparing(group -> group.name));
            return result;
        }

        boolean hasDetails() { return !children.isEmpty(); }

        // Skip the redundant level when the API has only one label, e.g. "В обработке".
        Group details() {
            Group same = children.get(name);
            return children.size() == 1 && same != null && same.hasDetails() ? same : this;
        }
    }

    final Group categories = new Group("");
    final Group shops = new Group("");

    // The warehouse has a separate BEVERAGES group. Keep the type (e.g. water)
    // below it while counting the purchase only once in the food total.
    static String[] categoryPath(String wide, String narrow) {
        if (wide.isEmpty()) wide = narrow;
        if (wide.equals("Напитки")) {
            return narrow.isEmpty() || narrow.equals(wide)
                    ? new String[]{"Продукты", wide}
                    : new String[]{"Продукты", wide, narrow};
        }
        return narrow.isEmpty() || narrow.equals(wide)
                ? new String[]{wide} : new String[]{wide, narrow};
    }

    void addItem(String shop, String wide, String narrow, String product, BigDecimal value) {
        String[] path = categoryPath(wide, narrow);
        String[] labels = java.util.Arrays.copyOf(path, path.length + 1);
        labels[path.length] = product;
        categories.add(value, labels);
        shops.add(value, shop, product);
    }

    void reconcile(String shop, BigDecimal receiptAmount, BigDecimal itemSum) {
        BigDecimal difference = receiptAmount.subtract(itemSum);
        if (difference.signum() != 0) {
            categories.add(difference, ADJUSTMENT, shop);
            shops.add(difference, shop, ADJUSTMENT);
        }
    }

    /** Pie angles are only meaningful for positive values. Show credits separately. */
    static BigDecimal positiveTotal(List<Group> rows) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Group row : rows) if (row.amount.signum() > 0) sum = sum.add(row.amount);
        return sum;
    }

    static String percentage(BigDecimal part, BigDecimal positiveTotal) {
        if (part.signum() <= 0 || positiveTotal.signum() <= 0) return "";
        BigDecimal share = part.movePointRight(2).divide(positiveTotal, 1, RoundingMode.HALF_UP);
        if (share.signum() == 0) return "<0,1%";
        if (share.intValue() == 100 && part.compareTo(positiveTotal) < 0) return ">99,9%";
        return share.stripTrailingZeros().toPlainString().replace('.', ',') + "%";
    }
}
