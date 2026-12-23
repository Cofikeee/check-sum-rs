package rs.checksum;

import org.junit.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import rs.checksum.PriceCatalogue.Group;
import rs.checksum.PriceCatalogue.Item;
import rs.checksum.PriceCatalogue.Point;
import rs.checksum.PriceCatalogue.Order;

import static org.junit.Assert.*;

public final class PriceCatalogueTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 22);

    private static Item item(String name, String shop, String kind, String brand, String variant, String group,
                             String unit, String size, String price, String pack, int daysAgo) {
        Point point = new Point(TODAY.minusDays(daysAgo), price == null ? null : new BigDecimal(price),
                pack == null ? null : new BigDecimal(pack));
        return new Item(name, 7, name, shop, kind, brand, variant, group, unit,
                size == null ? null : new BigDecimal(size), pack == null, List.of(point));
    }

    @Test public void searchMatchesVariantButKeepsAlternativesAcrossBrandsAndShops() {
        Item pilos = item("Mleko sveže", "Lidl", "Молоко", "Pilos", "2,8%", "", "l", "0.90", "100", "90", 1);
        Item other = item("Mleko", "Maxi", "молоко", "", "3,2%", "", "l", "2", "95", "190", 2);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(pilos, other));
        for (String query : List.of("СВЕЖЕ", "молоко", "2.8%", "900 мл", "lidl Pilos", "MAXI")) {
            var results = data.find(false, query);
            assertEquals(query, 1, results.groups().size());
            assertEquals(List.of(other, pilos), results.groups().get(0).items);
        }
        assertEquals("Lidl · Pilos · 2,8% · 900 мл", pilos.description());
        assertTrue(data.find(false, "Maxi Pilos").groups().isEmpty());
        List<Item> items = data.find(false, "").groups().get(0).items;
        assertEquals(List.of(pilos, other), PriceCatalogue.rank(items, null, null, true));
        assertEquals(List.of(pilos), PriceCatalogue.rank(items, "pilos", "LIDL", false));
        assertEquals(List.of(other), PriceCatalogue.rank(items, "", null, false));
        assertTrue(PriceCatalogue.rank(items, "Pilos", "Maxi", false).isEmpty());
    }

    @Test public void groupsRankByVisibleVariantCountThenTitleAcrossPeriodsAndSearch() {
        Item water = item("A", "Lidl", "Вода", "", "", "", "l", "1", "70", "70", 1);
        Item water2 = item("B", "DIS", "Вода", "", "", "", "l", "1", "80", "80", 1);
        Item oldWater = item("C", "Maxi", "Вода", "", "", "", "l", "1", "60", "60", 90);
        Item manual = item("D", "Lidl", "Квас", "", "", "Напитки", "l", "1", "110", "110", 1);
        Item manual2 = item("E", "DIS", "Морс", "", "", "Напитки", "l", "1", "100", "100", 1);
        Item juice = item("F", "Lidl", "Сок", "", "", "", "l", "1", "140", "140", 1);
        Item juice2 = item("G", "DIS", "Сок", "", "", "", "l", "1", "150", "150", 1);
        Item juice3 = item("H", "Maxi", "Сок", "", "", "", "l", "1", "130", "130", 1);
        Item unknown = item("I", "Lidl", "Вода", "", "", "", "l", null, null, "80", 1);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(manual, manual2, juice, juice2, juice3,
                water, water2, oldWater, unknown));
        for (String query : List.of("", "Lidl")) {
            var recent = data.find(false, query).groups();
            assertEquals(List.of("Сок", "Вода", "Напитки"), recent.stream().map(g -> g.title).toList());
            assertEquals(List.of(3, 2, 2), recent.stream().map(g -> g.items.size()).toList());
            var all = data.find(true, query).groups();
            assertEquals(List.of("Вода", "Сок", "Напитки"), all.stream().map(g -> g.title).toList());
        }
    }

    @Test public void milkSearchKeepsTheTwoKindsSeparateAcrossLanguages() {
        Item fresh = item("SV. ML.", "Lidl", "Sveže mleko", "", "", "", "l", "1", "110", "110", 0);
        Item shelf = item("UHT", "Maxi", "Mleko", "", "", "", "l", "1", "99", "99", 0);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(fresh, shelf));
        for (String query : List.of("молоко", "mleko")) assertEquals(2, data.find(false, query).groups().size());
        for (String query : List.of("свежее молоко", "sveze mleko", "sveže")) {
            var matches = data.find(false, query).groups();
            assertEquals(1, matches.size());
            assertEquals(List.of(fresh), matches.get(0).items);
        }
    }

    @Test public void manualGroupsOverrideKindsAndNeverMixUnitsOrSameNamedKinds() {
        Item one = item("A", "S", "Персики", "", "", "Фрукты", "kg", "1", "100", null, 0);
        Item two = item("B", "S", "Яблоки", "", "", "фрукты", "kg", "0.500", "120", "60", 0);
        Item juice = item("C", "S", "Сок", "", "", "Фрукты", "l", "1", "110", "110", 0);
        Item normal = item("D", "S", "Фрукты", "", "", "", "kg", "1", "120", null, 0);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(one, two, juice, normal));
        assertEquals(3, data.find(false, "Фрукты").groups().size());
        Group group = data.find(false, "персики").groups().get(0);
        assertTrue(group.manual);
        assertEquals(List.of(one, two), group.items);
        assertEquals(List.of(two), PriceCatalogue.rank(group.items, null, null, true));
        assertEquals("500 г", PriceText.size(two.size(), two.unit()));
        assertEquals(1, data.groups.size());
        assertEquals(4, data.kinds.size());
    }

    @Test public void separatePacksRankByLastPurchaseNotAnAverageOrHistoricalMinimum() {
        Item single = new Item("one", 0, "Kinder", "S", "Kinder Surprise", "", "", "", "pcs",
                BigDecimal.ONE, false, List.of(new Point(TODAY.minusDays(2), BigDecimal.ONE, BigDecimal.ONE),
                new Point(TODAY, BigDecimal.TEN, BigDecimal.TEN)));
        Item triple = item("3", "S", "Kinder Surprise", "", "", "", "pcs", "3", "9", "27", 3);
        Item six = item("6", "S", "Kinder Surprise", "", "", "", "pcs", "6", "8", "48", 4);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(single, triple, six));
        List<Item> items = data.find(false, "").groups().get(0).items;
        assertEquals(List.of(six, triple, single), items);
        assertEquals(List.of(single, triple, six), PriceCatalogue.rank(items, null, null, true));
        assertEquals("6 шт.", PriceText.size(six.size(), six.unit()));
    }

    @Test public void ninetyCalendarDaysIncludeAsOfAndExposeOlderGroupsOnDemand() {
        Item now = item("Сегодня", "S", "Вода", "", "", "", "l", "1", "100", "100", 0);
        Item first = item("Граница", "S", "Вода", "", "", "", "l", "1", "80", "80", 89);
        Item older = item("Вчера", "S", "Вода", "", "", "", "l", "1", "70", "70", 90);
        Item oldGroup = item("Старое", "S", "Сок", "", "", "Напитки", "l", "1", "50", "50", 150);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(now, first, older, oldGroup));
        Group water = data.find(false, "").groups().get(0);
        assertEquals(List.of(first, now), water.items);
        assertEquals(List.of(older, first, now), data.items(water, true));
        assertTrue(data.find(false, "Напитки").groups().isEmpty());
        assertEquals(2, data.find(true, "").groups().size());
        assertTrue(data.groups.contains("Напитки"));
    }

    @Test public void incompleteRowsNeverEnterEitherRanking() {
        Item a = item("A", "S", "", "", "", "Вода", "l", "1", "50", "50", 1);
        Item b = item("B", "S", "Вода", "", "", "", "", "1", "60", "60", 1);
        Item c = item("C", "S", "Вода", "", "", "", "l", null, null, "80", 1);
        Item d = item("D", "S", "Вода", "", "", "", "pcs", "0.5", "70", "35", 1);
        Item e = item("E", "S", "Вода", "", "", "", "l", "1", null, "70", 95);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(a, b, c, d, e));
        assertTrue(data.find(true, "").groups().isEmpty());
        assertEquals(List.of(a, b, c, d), data.find(false, "Вода").unknown());
        assertEquals(5, data.find(true, "").unknown().size());
    }

    @Test public void missingPacksStayReachableWithinTheirOwnGroupOnly() {
        Item one = item("Single", "S", "Шоколад", "", "", "", "pcs", "1", "75", "75", 2);
        Item another = item("Pack", "B", "Шоколад", "", "", "", "pcs", null, null, "270", 1);
        Item wrong = item("Weight", "B", "Шоколад", "", "", "", "kg", null, null, "210", 1);
        Item older = item("Old", "B", "Шоколад", "", "", "", "", null, null, "130", 120);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(one, another, wrong, older));
        Group selection = data.find(false, "").groups().get(0);
        assertEquals(List.of(one), selection.items);
        assertEquals(List.of(another), data.incomplete(selection, false));
        assertEquals(List.of(another, older), data.incomplete(selection, true));
    }

    @Test public void editsAreSparseAndMeasuredUnitsStayFixed() {
        Item measured = item("X", "S", "Сыр", "", "", "Нарезка", "kg", "1", "450", null, 0);
        assertEquals(Map.of("group", "", "variant", "20 %"),
                PriceEditor.changes(measured, "Сыр", "", "20 %", "", "pcs", "4"));
        Item pack = item("Y", "S", "Сыр", "", "", "", "kg", "0.9", "100", "90", 0);
        assertTrue(PriceEditor.changes(pack, "Сыр", "", "", "", "kg", "0,900000").isEmpty());
        assertTrue(PriceEditor.changes(pack, "Сыр", "", "", "", "g", "900").isEmpty());
        assertEquals(Map.of("size", "0.15"), PriceEditor.changes(pack, "Сыр", "", "", "", "g", "150"));
        assertThrows(IllegalArgumentException.class,
                () -> PriceEditor.changes(pack, "Сыр", "", "", "", "g", "0,0001"));
        assertEquals(Map.of("unit", "l", "size", "0.9"),
                PriceEditor.changes(pack, "Сыр", "", "", "", "l", "0,9"));
        assertEquals(Map.of("size", "0.000001"), PriceEditor.changes(pack, "Сыр", "", "", "", "kg", "0,000001"));
        assertEquals(Map.of("size", "100000", "unit", "pcs"),
                PriceEditor.changes(pack, "Сыр", "", "", "", "pcs", "100000"));
        for (String bad : List.of("0", "-1", "100001", "0.0000001", "1e2", "1,2.3"))
            assertThrows(IllegalArgumentException.class, () -> PriceEditor.changes(pack, "Сыр", "", "", "", "l", bad));
        assertThrows(IllegalArgumentException.class,
                () -> PriceEditor.changes(pack, "Сыр", "", "", "", "pcs", "1,5"));
        assertThrows(IllegalArgumentException.class,
                () -> PriceEditor.changes(pack, "Сыр", "A".repeat(81), "", "", "kg", "1"));
    }

    @Test public void bottlesAndMultipacksUseContentsOfOnePack() {
        Item water = item("Voda", "S", "Вода", "", "", "", "l", null, null, "90", 0);
        assertEquals(Map.of("size", "0.968"), PriceEditor.changes(water, "Вода", "", "", "", "ml", "968"));
        assertEquals("Укажи объём упаковки", water.missing());
        Item milk = item("Mleko", "S", "Mleko", "", "", "", "l", "0.968", "152.89", "148", 1);
        assertTrue(PriceEditor.changes(milk, "Mleko", "", "", "", "ml", "968").isEmpty());
        var bottles = new PriceCatalogue.Sale(new BigDecimal("2.00"), "kom", new BigDecimal("148"),
                new BigDecimal("296"), "Молочные продукты");
        assertEquals("2 шт. × 148,00 = 296,00 RSD", bottles.line());
        Item pack = new Item("key", 1, "Milk", "Shop", "Молоко", "", "", "", "l", milk.size(),
                false, milk.history(), bottles, false);
        assertEquals("Всего 1,936 л · 152,89 RSD/л", pack.comparison());
        var loose = new PriceCatalogue.Sale(new BigDecimal("0.138"), "", new BigDecimal("499.99"),
                new BigDecimal("69"), "Овощи");
        assertEquals("0,138 × 499,99 = 69,00 RSD", loose.line());
        var discount = new PriceCatalogue.Sale(new BigDecimal("2"), "pcs", new BigDecimal("90"),
                new BigDecimal("150"), "");
        assertFalse(discount.line().contains("="));
        assertTrue(discount.line().contains("150,00 RSD"));
        assertEquals("500 мл · 100,00 RSD", new PriceCatalogue.Sale(BigDecimal.valueOf(500), "ml", null,
                BigDecimal.valueOf(100), "").line());
    }

    private static Item draft(String key, String name, String shop, int daysAgo) {
        Point point = new Point(TODAY.minusDays(daysAgo), null, BigDecimal.valueOf(120));
        var sale = new PriceCatalogue.Sale(BigDecimal.ONE, "kom", BigDecimal.valueOf(120),
                BigDecimal.valueOf(120), "Молочные продукты");
        return new Item(key, 1, name, shop, "Sveže mleko", "Pilos", "2,8%", "", "l", null,
                false, List.of(point), sale, false);
    }

    @Test public void reviewSearchUsesEveryWordAndSortsByLatestPurchase() {
        Item b = draft("b", "Beta", "Lidl", 0);
        Item a = draft("a", "Alpha", "DIS", 4);
        Item c = draft("c", "Charlie", "Lidl", 6);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(b, a, c));
        assertEquals(List.of(b, a, c), data.review(null, true, "", false, Order.NEWEST_FIRST));
        assertEquals(List.of(c, a, b), data.review(null, true, "", false, Order.OLDEST_FIRST));
        assertEquals(List.of(a, b, c), data.review(null, true, "", false, Order.NAME_ASC));
        assertEquals(List.of(c, b, a), data.review(null, true, "", false, Order.NAME_DESC));
        assertEquals(List.of(b, c), data.review(null, true, " МОЛОКО   lidl  2.8 ", false, Order.NEWEST_FIRST));
        assertEquals(List.of(a), data.review(null, false, "pilos молочные dis alp", false, Order.NAME_ASC));
        assertEquals(List.of(c), data.review(null, true, "sveze charl", false, Order.NAME_DESC));
        assertTrue(data.review(null, false, "alpha lidl", false, Order.NAME_DESC).isEmpty());
    }

    @Test public void onlyTheSelectedVariantIsHiddenAndRemainsAccessibleWhenNothingIsVisible() {
        Item one = draft("one", "MILK", "Maxi", 0);
        Item two = draft("two", "MILK", "Lidl", 95);
        Item known = item("Fresh", "Shop", "Sveže mleko", "", "", "", "l", "1", "100", "100", 0);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(one, two, known));
        Group group = data.find(false, "").groups().get(0);
        data.setHidden(one.key(), true, null);
        assertTrue(data.find(false, "").unknown().isEmpty());
        assertEquals(1, data.find(false, "milk").hiddenCount());
        assertEquals(0, data.find(false, "lidl").hiddenCount());
        assertEquals(List.of(two), data.incomplete(group, true));
        assertEquals(List.of(one), data.review(group, true, "MAXI", true, Order.NAME_ASC));
        assertEquals(List.of(two), data.review(null, true, "milk", false, Order.NAME_ASC));
        assertTrue(data.review(null, false, "milk", false, Order.NAME_ASC).isEmpty());
        assertEquals(List.of(known), data.items(group, false));
        data.setHidden(one.key(), false, null);
        assertEquals(List.of(one), data.find(false, "").unknown());
        assertEquals(0, data.find(true, "").hiddenCount());
        assertTrue(data.review(null, true, "", true, Order.NAME_ASC).isEmpty());
    }

    @Test public void reviewOrdersByDistinctReceiptCountAndKeepsTheDisplayedCount() {
        Item once = draft("a", "Alpha", "Lidl", 2);
        Item twice = draft("b", "Beta", "Maxi", 1);
        Item old = draft("c", "Other", "Lidl", 99);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(once, twice, old));
        for (int n = 1; n <= 3; n++) {
            data.links.add(once, "a", new PriceLinks.Line(false, 1, n), once.last(), BigDecimal.ONE);
            data.links.add(old, "c", new PriceLinks.Line(false, n + 5, n + 10), old.last(), BigDecimal.ONE);
        }
        for (int n = 1; n <= 2; n++)
            data.links.add(twice, "b", new PriceLinks.Line(false, n + 1, n + 3), twice.last(), BigDecimal.ONE);
        assertEquals(1, data.links.count(once));
        assertEquals(List.of(twice, once), data.review(null, false, "", false, Order.MOST_RECEIPTS));
        assertEquals(List.of(old, twice, once), data.review(null, true, "", false, Order.MOST_RECEIPTS));
        assertEquals(List.of(once, twice, old), data.review(null, true, "", false, Order.FEWEST_RECEIPTS));
        assertEquals(List.of(old, once), data.review(null, true, "Lidl", false, Order.MOST_RECEIPTS));
        assertTrue(Order.choices(true).containsAll(Order.choices(false)));
        assertFalse(Order.choices(false).contains(Order.LAST_HIDDEN));
        data.setHidden(once.key(), true, OffsetDateTime.parse("2026-12-22T17:00:00+01:00"));
        data.setHidden(twice.key(), true, OffsetDateTime.parse("2026-12-22T15:00:00+01:00"));
        assertEquals(List.of(twice, once), data.review(null, true, "", true, Order.MOST_RECEIPTS));
        assertEquals(List.of(once, twice), data.review(null, true, "", true, Order.FEWEST_RECEIPTS));
        assertEquals(List.of(once, twice), data.review(null, true, "", true, Order.LAST_HIDDEN));
    }

    @Test public void hiddenOrdersUseActualInstantsWithUnknownDatesLastAndRespectRestore() {
        Item a = draft("a", "Alpha", "Lidl", 0);
        Item b = draft("b", "Beta", "Lidl", 1);
        Item old = draft("c", "Cached", "Maxi", 2);
        PriceCatalogue data = new PriceCatalogue(TODAY, List.of(a, b, old));
        data.setHidden(a.key(), true, OffsetDateTime.parse("2026-12-22T12:00:01+01:00"));
        data.setHidden(b.key(), true, OffsetDateTime.parse("2026-12-22T11:00:03Z"));
        data.setHidden(old.key(), true, null);
        assertEquals(List.of(b, a, old), data.review(null, true, "", true, Order.LAST_HIDDEN));
        assertEquals(List.of(a, b, old), data.review(null, true, "", true, Order.FIRST_HIDDEN));
        assertEquals(List.of(a, b), data.review(null, true, "lidl", true, Order.NEWEST_FIRST));
        data.setHidden(a.key(), false, null);
        assertNull(data.hiddenAt(a));
        assertEquals(List.of(b, old), data.review(null, true, "", true, Order.LAST_HIDDEN));
        data.setHidden(a.key(), true, OffsetDateTime.parse("2026-12-22T13:00:00+01:00"));
        assertEquals(List.of(a, b, old), data.review(null, true, "", true, Order.LAST_HIDDEN));
    }
}
