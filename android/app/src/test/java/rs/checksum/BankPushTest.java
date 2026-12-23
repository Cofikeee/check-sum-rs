package rs.checksum;

import org.junit.Test;
import java.time.Instant;
import static org.junit.Assert.*;

public class BankPushTest {
    private static final long WHEN = Instant.parse("2025-06-12T13:15:42Z").toEpochMilli();

    @Test public void recognizesFreedomPurchases() {
        var item = BankPush.parse("bank", "Market 123 Beograd", "-812.45 RSD. Розничная торговля, магазины", WHEN);
        assertEquals("812.45", item.get("amount"));
        assertEquals("2025-06-12", item.get("purchased"));
        assertEquals("RSD", item.get("currency"));
        assertEquals("Market 123 Beograd", item.get("merchant"));
        assertEquals("3456.78", BankPush.parse("bank", "Market 123 Beograd", "-3,456.78 RSD. Магазины", WHEN).get("amount"));
        assertEquals("355.00", BankPush.parse("bank", "K123", "−355,00 RSD. Розничная торговля", WHEN).get("amount"));
        assertEquals("84.95", BankPush.parse("bank", "321 - Market 101", "-84.95 RSD. Магазины", WHEN).get("amount"));
        assertEquals("491.20", BankPush.parse("bank", "Freedom", "Mini Market Beograd\n-491.20 RSD. Магазины", WHEN).get("amount"));
        assertEquals(item, BankPush.parse("bank", "Market 123 Beograd", "-812.45 RSD. Покупка", WHEN + 200));
        assertNotEquals(item, BankPush.parse("bank", "Market 123 Beograd", "-812.45 RSD. Покупка", WHEN + 60000));
    }

    @Test public void stripsFreedomDomainSuffixWithoutRelaxingSensitiveFilters() {
        String message = "-1,234.00 KZT. Игры и приложения";
        var clean = BankPush.parse("bank", "Games.example.com", message, WHEN);
        for (String separator : new String[]{" ", "\u00a0", "\u202f"}) {
            String title = "Games.example.com" + separator + "1234567890";
            var fields = BankPush.parse("bank", title, message, WHEN);
            assertEquals(clean, fields);
            assertEquals("1234.00", fields.get("amount"));
            assertEquals("Games.example.com", fields.get("merchant"));
            assertEquals("KZT", fields.get("currency"));
            assertFalse(fields.toString().contains("1234567890"));
            assertEquals(fields, BankPush.parse("bank", "Freedom", title + "\n" + message, WHEN));
        }
        for (String title : new String[]{"Market 1234567890", "Games.example.com 123456",
                "Games.example.com 1234567812345678", "Карта 1234567890", "https://shop.org 1234567890",
                "shop.org ****1234", "shop.org 1234567890 Код", "shop.org 1234567890 123456"}) {
            assertNull(title, BankPush.parse("bank", title, message, WHEN));
        }
        assertNull(BankPush.parse("bank", "Games.example.com 1234567890", message + " Код 654321", WHEN));
    }

    @Test public void ignoresSensitiveOrUnrelatedMessages() {
        for (String text : new String[]{"Код 123456", "+112.00 RSD", "112.00 RSD", "-50 RSD. Возврат",
                "-300 RSD. Перевод", "-12 KZT. Код подтверждения", "-12 RSD. Отказ", "-0.00 RSD",
                "-20.02 RSD. OTP", "-2 EUR. Declined", "-132.7 RSD", "-1,2,34 RSD", "-200 RSD. Снятие"})
            assertNull(text, BankPush.parse("bank", "Lidl", text, WHEN));
        assertNull(BankPush.parse("bank", "Карта 4444", "-300 KZT", WHEN));
        assertNull(BankPush.parse("bank", "Lidl 123456", "-300 KZT", WHEN));
    }
}
