package rs.checksum;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;

import org.junit.Test;

import rs.checksum.AnalyticsBreakdown.Group;

public class AnalyticsBreakdownTest {
    @Test public void groupsReceiptsByProductAndByShopAndAccountsForDiscounts() {
        AnalyticsBreakdown data = new AnalyticsBreakdown();
        data.addItem("DM", "Товары для дома", "Бытовая химия", "Мыло", new BigDecimal("12.25"));
        data.addItem("Maxi", "Товары для дома", "Бытовая химия", "Мыло", new BigDecimal("20.10"));
        data.addItem("Maxi", "Еда", "Выпечка", "Хлеб", new BigDecimal("19.90"));
        data.reconcile("Maxi", new BigDecimal("39.50"), new BigDecimal("40.00"));

        assertEquals(new BigDecimal("51.75"), data.shops.amount);
        assertEquals(data.shops.amount, data.categories.amount);
        assertEquals("Maxi", data.shops.rows().get(0).name);
        assertEquals(new BigDecimal("39.50"), data.shops.rows().get(0).amount);
        List<Group> groups = data.categories.rows();
        Group soap = groups.get(0).rows().get(0).rows().get(0);
        assertEquals("Мыло", soap.name);
        assertEquals(new BigDecimal("32.35"), soap.amount);
        assertFalse(soap.hasDetails());
        assertEquals(AnalyticsBreakdown.ADJUSTMENT, groups.get(2).name);
        assertEquals(new BigDecimal("-0.50"), groups.get(2).amount);
        assertEquals(new BigDecimal("52.25"), AnalyticsBreakdown.positiveTotal(groups));
    }

    @Test public void skipsRedundantPendingHeadingButKeepsProducts() {
        AnalyticsBreakdown data = new AnalyticsBreakdown();
        data.addItem("Maxi", "В обработке", "В обработке", "Сок", BigDecimal.TEN);
        Group pending = data.categories.rows().get(0);
        assertTrue(pending.hasDetails());
        assertEquals("Сок", pending.details().rows().get(0).name);
    }

    @Test public void beveragesArePartOfFoodAndKeepTheirType() {
        AnalyticsBreakdown data = new AnalyticsBreakdown();
        data.addItem("Lidl", "Напитки", "Вода", "Prolom", new BigDecimal("99.50"));
        data.addItem("Lidl", "Напитки", "Напитки", "Сок", BigDecimal.TEN);
        data.addItem("Lidl", "Продукты", "Выпечка", "Хлеб", BigDecimal.ONE);
        assertEquals(1, data.categories.rows().size());
        Group food = data.categories.rows().get(0);
        assertEquals("Продукты", food.name);
        assertEquals(new BigDecimal("110.50"), food.amount);
        assertEquals(data.shops.amount, food.amount);
        Group drinks = food.rows().get(0);
        assertEquals("Напитки", drinks.name);
        assertEquals(new BigDecimal("109.50"), drinks.amount);
        assertEquals("Вода", drinks.rows().get(0).name);
        assertEquals("Prolom", drinks.rows().get(0).rows().get(0).name);
        assertEquals("Сок", drinks.rows().get(1).name);
    }

    @Test public void avoidsMisleadingPercentagesForTinySharesAndReturns() {
        BigDecimal sum = new BigDecimal("10000");
        assertEquals("", AnalyticsBreakdown.percentage(BigDecimal.ONE.negate(), sum));
        assertEquals("", AnalyticsBreakdown.percentage(BigDecimal.ZERO, BigDecimal.ZERO));
        assertEquals("<0,1%", AnalyticsBreakdown.percentage(BigDecimal.ONE, sum));
        assertEquals(">99,9%", AnalyticsBreakdown.percentage(new BigDecimal("9999"), sum));
        assertEquals("100%", AnalyticsBreakdown.percentage(sum, sum));
        assertEquals("12,5%", AnalyticsBreakdown.percentage(new BigDecimal("1250"), sum));
    }
}
