package rs.checksum;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.text.Collator;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** The opaque key identifies one receipt variant, including its shop and package. */
final class PriceCatalogue {
    record Point(LocalDate date, BigDecimal price, BigDecimal packPrice, boolean per100g) {
        Point(LocalDate date, BigDecimal price, BigDecimal packPrice) {
            this(date, price, packPrice, false);
        }

        BigDecimal amount(boolean pack) { return pack ? packPrice : price; }
    }

    record Sale(BigDecimal quantity, String unit, BigDecimal unitPrice, BigDecimal total, String category) {
        String line() {
            String label = PriceText.saleUnit(unit);
            String qty = quantity.stripTrailingZeros().toPlainString().replace('.', ',')
                    + (label.isEmpty() ? "" : " " + label);
            String paid = Ui.money(total.toPlainString());
            if (unitPrice == null) return qty + " · " + paid;
            String price = Ui.money(unitPrice.toPlainString());
            // Discounts and price rounding can make the printed total differ.
            if (quantity.multiply(unitPrice).setScale(2, java.math.RoundingMode.HALF_UP).compareTo(total) != 0)
                return qty + " × " + price + " · итог " + paid;
            return qty + " × " + price.replace(" RSD", "") + " = " + paid;
        }
    }

    record Item(String key, long version, String name, String shop, String kind, String brand,
                String variant, String group, String unit, BigDecimal size, boolean measured,
                List<Point> history, Sale sale, boolean weightOption, OffsetDateTime addedAt) {
        Item(String key, long version, String name, String shop, String kind, String brand,
             String variant, String group, String unit, BigDecimal size, boolean measured, List<Point> history) {
            this(key, version, name, shop, kind, brand, variant, group, unit, size, measured, history, null, false, null);
        }

        OffsetDateTime added() {
            // Cached catalogues before 0.8.5 have no import timestamp.
            return addedAt != null ? addedAt : history.get(0).date().atStartOfDay().atOffset(ZoneOffset.UTC);
        }

        Point last() { return history.get(history.size() - 1); }
        String priceUnit() { return last().per100g() ? "100 г" : PriceText.unit(unit); }
        String title() { return group.isEmpty() ? kind : group; }

        private boolean knownSize() {
            return size != null && size.signum() > 0
                    && (!unit.equals("pcs") || size.stripTrailingZeros().scale() <= 0);
        }

        boolean comparable() {
            return !kind.isEmpty() && validUnit(unit) && knownSize() && last().price() != null;
        }

        String missing() {
            if (weightOption && !measured) return "Уточни, это вес в кг?";
            List<String> fields = new ArrayList<>();
            if (kind.isEmpty()) fields.add("вид");
            if (!validUnit(unit)) fields.add("единицу");
            if (!measured && !knownSize()) fields.add(switch (unit) {
                case "kg" -> "вес упаковки";
                case "l" -> "объём упаковки";
                case "pcs" -> "число штук в упаковке";
                default -> "фасовку";
            });
            return fields.isEmpty() ? "Нет цены за единицу" : "Укажи " + String.join(", ", fields);
        }

        String comparison() {
            if (sale == null || !knownSize() || last().price() == null) return "";
            String rate = Ui.money(last().price().toPlainString()) + "/" + priceUnit();
            if (measured) return rate;
            BigDecimal contents = sale.quantity().multiply(size);
            return "Всего " + PriceText.size(contents, unit) + " · " + rate;
        }

        String description() { return description(true); }

        String description(boolean includeName) {
            List<String> parts = new ArrayList<>();
            parts.add(shop.isEmpty() ? "Без магазина" : shop);
            if (!brand.isEmpty()) parts.add(brand);
            if (!variant.isEmpty()) parts.add(variant);
            if (includeName && brand.isEmpty() && variant.isEmpty()) parts.add(name);
            if (measured) parts.add(switch (unit) {
                case "kg" -> "на вес";
                case "l" -> "на розлив";
                default -> "поштучно";
            });
            else if (size != null && validUnit(unit)) parts.add(PriceText.size(size, unit));
            return String.join(" · ", parts);
        }

        String index() {
            String amount = size == null ? "" : size.stripTrailingZeros().toPlainString() + unit;
            String display = !measured && knownSize() && validUnit(unit) ? PriceText.size(size, unit) : "";
            StringBuilder index = new StringBuilder();
            String alias = switch (kind) {
                case "Sveže mleko" -> "Свежее молоко";
                case "Mleko" -> "Молоко";
                default -> "";
            };
            for (String field : new String[]{name, kind, alias, group, brand, variant, shop, amount, display,
                    sale == null ? "" : sale.category()})
                if (!field.isEmpty()) index.append(PriceText.search(field)).append('\n');
            return index.toString();
        }
    }

    private record Key(String title, boolean manual, String unit) {}

    static final class Group {
        final String title, unit;
        final boolean manual;
        final List<Item> items = new ArrayList<>();

        Group(Item item) {
            title = item.title();
            unit = item.unit();
            manual = !item.group().isEmpty();
        }
    }

    record Results(List<Group> groups, List<Item> unknown, int hiddenCount) {}

    enum Order {
        MOST_RECEIPTS("По числу чеков ↓", "Сначала больше чеков"),
        FEWEST_RECEIPTS("По числу чеков ↑", "Сначала меньше чеков"),
        LAST_HIDDEN("По дате скрытия ↓", "Сначала недавно скрытые"),
        FIRST_HIDDEN("По дате скрытия ↑", "Сначала давно скрытые"),
        NEWEST_FIRST("По дате добавления ↓", "Сначала недавно добавленные"),
        OLDEST_FIRST("По дате добавления ↑", "Сначала давно добавленные"),
        NAME_ASC("По названию ↑", "По названию · А–Я"),
        NAME_DESC("По названию ↓", "По названию · Я–А");

        final String title, label;

        Order(String title, String label) {
            this.title = title;
            this.label = label;
        }

        static List<Order> choices(boolean hidden) {
            List<Order> options = new ArrayList<>();
            if (hidden) {
                options.add(LAST_HIDDEN);
                options.add(FIRST_HIDDEN);
            }
            options.addAll(Arrays.asList(MOST_RECEIPTS, FEWEST_RECEIPTS, NEWEST_FIRST, OLDEST_FIRST, NAME_ASC, NAME_DESC));
            return options;
        }

        Comparator<Item> comparator(PriceCatalogue catalogue) {
            Collator alphabet = Collator.getInstance(Ui.RU);
            alphabet.setStrength(Collator.PRIMARY);
            Comparator<Item> byName = Comparator.comparing(Item::name, alphabet);
            Comparator<Item> byDate = Comparator.comparing(Item::added, OffsetDateTime.timeLineOrder());
            Comparator<Item> byCount = Comparator.comparingInt(catalogue.links::count);
            Comparator<OffsetDateTime> time = OffsetDateTime.timeLineOrder();
            Comparator<Item> sort = switch (this) {
                case MOST_RECEIPTS -> byCount.reversed().thenComparing(byDate.reversed()).thenComparing(byName);
                case FEWEST_RECEIPTS -> byCount.thenComparing(byDate.reversed()).thenComparing(byName);
                // Older offline catalogues have only a boolean. Undated rows go last in either direction.
                case LAST_HIDDEN, FIRST_HIDDEN -> Comparator.comparing(catalogue::hiddenAt,
                        Comparator.nullsLast(this == LAST_HIDDEN ? time.reversed() : time)).thenComparing(byName);
                case NEWEST_FIRST -> byDate.reversed().thenComparing(byName);
                case OLDEST_FIRST -> byDate.thenComparing(byName);
                case NAME_ASC -> byName;
                case NAME_DESC -> byName.reversed();
            };
            return sort.thenComparing(Item::shop, alphabet).thenComparing(Item::key);
        }
    }

    private static final Comparator<Item> NEWEST = Comparator.comparing((Item i) -> i.last().date())
            .reversed().thenComparing(Item::name, String.CASE_INSENSITIVE_ORDER);
    private static final Comparator<Item> CHEAPEST = Comparator.comparing((Item i) -> i.last().price())
            .thenComparing(NEWEST);

    final LocalDate asOf;
    final PriceLinks links;
    final Set<String> kinds = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    final Set<String> groups = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, String> index = new HashMap<>();
    private final Results recent, all;
    private final Map<String, OffsetDateTime> hidden = new HashMap<>();

    PriceCatalogue(LocalDate asOf, List<Item> items) {
        this(asOf, items, new PriceLinks());
    }

    private PriceCatalogue(LocalDate asOf, List<Item> items, PriceLinks links) {
        this.asOf = asOf;
        this.links = links;
        List<Item> current = new ArrayList<>();
        LocalDate start = asOf.minusDays(89);
        for (Item item : items) {
            if (!item.kind().isEmpty()) kinds.add(item.kind());
            if (!item.group().isEmpty()) groups.add(item.group());
            index.put(item.key(), item.index());
            LocalDate date = item.last().date();
            if (!date.isBefore(start) && !date.isAfter(asOf)) current.add(item);
        }
        recent = collect(current);
        all = collect(items);
    }

    static PriceCatalogue read(JSONObject data) throws JSONException {
        JSONArray rows = data.getJSONArray("catalogue");
        List<Item> items = new ArrayList<>(rows.length());
        PriceLinks links = new PriceLinks();
        Map<String, OffsetDateTime> hiddenKeys = new HashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (row.optBoolean("hidden")) hiddenKeys.put(row.getString("key"), readHiddenAt(row));
            JSONArray points = row.getJSONArray("history");
            if (points.length() == 0) throw new JSONException("Empty price history");
            List<Point> history = new ArrayList<>(points.length());
            for (int n = 0; n < points.length(); n++) {
                JSONObject point = points.getJSONObject(n);
                // Older cached responses contain only the price per kilogram.
                boolean per100g = !point.isNull("price_100g");
                history.add(new Point(LocalDate.parse(point.getString("date")),
                        decimal(point, per100g ? "price_100g" : "price"), decimal(point, "pack_price"), per100g));
            }
            JSONObject purchase = row.optJSONObject("last_purchase");
            Sale sale = purchase == null ? null : new Sale(decimal(purchase, "quantity"), text(purchase, "unit"),
                    decimal(purchase, "unit_price"), decimal(purchase, "total"), text(purchase, "category"));
            Item item = new Item(row.getString("key"), row.getLong("version"), row.getString("name"),
                    text(row, "shop"), text(row, "kind"), text(row, "brand"), text(row, "variant"),
                    text(row, "group"), text(row, "unit"), decimal(row, "size"), row.getBoolean("measured"), history, sale,
                    row.optBoolean("weight_option"),
                    row.isNull("added_at") ? null : OffsetDateTime.parse(row.getString("added_at")));
            items.add(item);
            String group = text(row, "receipt_group");
            for (int n = 0; !group.isEmpty() && n < points.length(); n++) {
                JSONObject point = points.getJSONObject(n);
                PriceLinks.Line line = new PriceLinks.Line(point.optBoolean("manual"),
                        point.optLong("receipt_id"), point.optLong("item_id"));
                links.add(item, group, line, history.get(n), decimal(point, "total"));
            }
        }
        PriceCatalogue catalogue = new PriceCatalogue(LocalDate.parse(data.getString("as_of")), items, links);
        catalogue.hidden.putAll(hiddenKeys);
        return catalogue;
    }

    private static String text(JSONObject row, String key) {
        return row.isNull(key) ? "" : row.optString(key).trim();
    }

    private static BigDecimal decimal(JSONObject row, String key) throws JSONException {
        return row.isNull(key) ? null : new BigDecimal(row.getString(key));
    }

    static boolean validUnit(String unit) {
        return unit.equals("kg") || unit.equals("l") || unit.equals("pcs");
    }

    private static Results collect(List<Item> items) {
        Map<Key, Group> byKind = new HashMap<>();
        List<Item> unknown = new ArrayList<>();
        for (Item item : items) {
            if (!item.comparable()) {
                unknown.add(item);
                continue;
            }
            // Search transliteration must never merge distinct kinds, groups or units.
            Key key = new Key(item.title().toLowerCase(Locale.ROOT), !item.group().isEmpty(), item.unit());
            byKind.computeIfAbsent(key, k -> new Group(item)).items.add(item);
        }
        List<Group> groups = new ArrayList<>(byKind.values());
        // Put useful comparisons ahead of the long tail of one-off purchases.
        groups.sort(Comparator.comparing((Group g) -> g.items.size() == 1)
                .thenComparing(g -> !g.manual)
                .thenComparing(g -> g.title, String.CASE_INSENSITIVE_ORDER).thenComparing(g -> g.unit));
        for (Group group : groups) group.items.sort(CHEAPEST);
        unknown.sort(NEWEST);
        return new Results(groups, unknown, 0);
    }

    private static String[] keywords(String query) {
        if (query.trim().isEmpty()) return new String[0];
        String[] words = query.trim().split("\\s+");
        for (int i = 0; i < words.length; i++) words[i] = PriceText.search(words[i]);
        return words;
    }

    static OffsetDateTime readHiddenAt(JSONObject row) throws JSONException {
        return row.isNull("hidden_at") ? null : OffsetDateTime.parse(row.getString("hidden_at"));
    }

    OffsetDateTime hiddenAt(Item item) { return hidden.get(item.key()); }

    void setHidden(String key, boolean value, OffsetDateTime hiddenAt) {
        if (value) hidden.put(key, hiddenAt);
        else hidden.remove(key);
    }

    Results find(boolean entireHistory, String query) {
        Results source = entireHistory ? all : recent;
        if (query.trim().isEmpty() && hidden.isEmpty()) return source;
        String[] words = keywords(query);
        List<Group> hits = new ArrayList<>();
        for (Group group : source.groups()) {
            for (Item item : group.items) {
                if (matches(item, words)) {
                    hits.add(group);
                    break; // Keep all comparable alternatives, even when the match was a single brand.
                }
            }
        }
        List<Item> unknown = new ArrayList<>();
        int count = 0;
        for (Item item : source.unknown()) {
            if (!matches(item, words)) continue;
            if (hidden.containsKey(item.key())) count++;
            else unknown.add(item);
        }
        return new Results(hits, unknown, count);
    }

    private boolean matches(Item item, String[] words) {
        String value = index.get(item.key());
        for (String word : words) if (!value.contains(word)) return false;
        return true;
    }

    List<Item> items(Group selected, boolean entireHistory) {
        for (Group group : (entireHistory ? all : recent).groups()) {
            if (group.unit.equals(selected.unit) && group.manual == selected.manual
                    && group.title.equalsIgnoreCase(selected.title)) return group.items;
        }
        return Collections.emptyList();
    }

    List<Item> incomplete(Group selected, boolean entireHistory) {
        return review(selected, entireHistory, "", false, null);
    }

    List<Item> review(Group selected, boolean entireHistory, String query, boolean hiddenOnly, Order order) {
        String[] words = keywords(query);
        List<Item> result = new ArrayList<>();
        for (Item item : (entireHistory ? all : recent).unknown()) {
            if (hidden.containsKey(item.key()) != hiddenOnly || !matches(item, words)) continue;
            if (selected == null || (item.title().equalsIgnoreCase(selected.title)
                    && selected.manual == !item.group().isEmpty()
                    && (item.unit().isEmpty() || item.unit().equals(selected.unit)))) result.add(item);
        }
        if (order != null) result.sort(order.comparator(this));
        return result;
    }

    static List<Item> rank(List<Item> items, String brand, String shop, boolean pack) {
        List<Item> result = new ArrayList<>();
        for (Item item : items) {
            if (!item.comparable()) continue;
            if (brand != null && !brand.equalsIgnoreCase(item.brand())) continue;
            if (shop != null && !shop.equalsIgnoreCase(item.shop())) continue;
            if (pack && (item.measured() || item.last().packPrice() == null)) continue;
            result.add(item);
        }
        result.sort(pack ? Comparator.comparing((Item item) -> item.last().packPrice()).thenComparing(NEWEST)
                : CHEAPEST);
        return result;
    }
}
