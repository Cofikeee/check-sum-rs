package rs.checksum;

import org.junit.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import rs.checksum.PriceCatalogue.Item;
import rs.checksum.PriceCatalogue.Point;
import rs.checksum.PriceLinks.Line;

import static org.junit.Assert.*;

public final class PriceLinksTest {
    private final LocalDate day = LocalDate.of(2026, 12, 23);

    private Item item(String shop, String size) {
        return new Item(shop + size, 0, "Молоко", shop, "Mleko", "Pilos", "", "",
                "l", new BigDecimal(size), false, List.of(new Point(day, BigDecimal.TEN, BigDecimal.TEN)));
    }

    @Test public void linkedReceiptsUseEntireHistoryAcrossShopsAndKeepSourcesDistinct() {
        PriceLinks links = new PriceLinks();
        Item a = item("Lidl", "1"), b = item("Maxi", "1"), c = item("Maxi", "2");
        Line first = new Line(false, 2, 7), manual = new Line(true, 2, 2);
        links.add(a, "one", first, a.last(), new BigDecimal("110.05"));
        links.add(a, "one", new Line(false, 2, 2), a.last(), new BigDecimal("90.5"));
        links.add(b, "one", manual, new Point(day.minusMonths(8), BigDecimal.TEN, BigDecimal.TEN), new BigDecimal("99"));
        links.add(c, "two", new Line(false, 2, 9), c.last(), BigDecimal.TEN);
        assertSame(a, links.find(first).item());
        assertSame(a, links.find(new Line(false, 2, 2)).item());
        assertSame(b, links.find(manual).item());
        assertNull(links.find(new Line(false, 3, 7)));
        assertEquals(2, links.count(a));
        assertEquals(1, links.count(c));
        assertEquals(links.receipts(b), links.receipts(a));
        assertEquals(first, links.receipts(b).get(0).line());
        assertEquals("200.55", links.receipts(a).get(0).total().toPlainString());
        assertEquals("Maxi", links.receipts(a).get(1).shop());
        assertEquals(manual, links.receipts(a).get(1).line());
    }

    @Test public void olderCacheWithoutLinksIsStillReadable() {
        PriceLinks links = new PriceLinks();
        Item a = item("Maxi", "1");
        links.add(a, "", new Line(false, 0, 0), a.last(), null);
        assertEquals(0, links.count(a));
        assertTrue(links.receipts(a).isEmpty());
    }
}
