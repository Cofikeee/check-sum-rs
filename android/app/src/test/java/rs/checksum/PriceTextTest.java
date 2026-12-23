package rs.checksum;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

public final class PriceTextTest {
    @Test public void searchWorksWithPackagesAndSerbianSpellings() {
        assertEquals(PriceText.search("Šećer 1 kg"), PriceText.search("Шећер 1КГ"));
        assertEquals(PriceText.search("KISELA VODA 0.5L"), PriceText.search("кисела вода 0,5 Л"));
        assertEquals(PriceText.search("Mleko 500ml"), PriceText.search("МЛЕКО 500 мл"));
        assertNotEquals(PriceText.search("Sir 2,8%"), PriceText.search("Sir 3,2%"));
    }

    @Test public void signedChangesAndMissingCoverage() {
        assertEquals("+1,25 RSD", PriceText.signed("1.25"));
        assertEquals("-1,25 RSD", PriceText.signed("-1.25"));
        assertEquals("0,00 RSD", PriceText.signed("0.00"));
        assertEquals("+2,4 %", PriceText.percent("2.40", true));
        assertEquals("100 %", PriceText.percent("100.00", false));
        assertEquals("—", PriceText.percent("null", false));
        assertEquals("01.02.25", PriceText.date("2025-02-01"));
    }
}
