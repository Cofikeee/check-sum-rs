package rs.checksum;

import org.junit.Test;
import static org.junit.Assert.*;

public class FreedomStatementTest {
    private static final String HEADER = "FREEDOM BANK KAZAKHSTAN JSC\nСчет KZ000000000000000000\nДвижение денег\n";
    private static final String ROW = "01.12.2026 54321 -1 234.00 Дата транзакции: 29.11.2026 Код авторизации: 98765\n"
            + "карты: 1111********1111 Сумма транзакции: 299,99 RSD\n"
            + "Операция: Покупка с нашей карты в чужом устройстве\n"
            + "12345678\\SRB\\BELGRADE\\LIDL 123\n";

    @Test public void purchaseUsesTransactionAmountAndDateAndNeverIncludesAccount() {
        var rows = FreedomStatement.parse(HEADER + ROW + "01.12.2026 12345 -500.00 Конвертация\n"
                + "02.12.2026 55555 600.00 Выплата вклада\n" + ROW.replace("-1 234", "1 234"));
        assertEquals(1, rows.size());
        var p = rows.get(0);
        assertEquals("299.99", p.get("amount"));
        assertEquals("RSD", p.get("currency"));
        assertEquals("2026-11-29", p.get("purchased"));
        assertEquals("LIDL 123", p.get("merchant"));
        assertFalse(p.toString().contains("KZ0000"));
        assertEquals(p, FreedomStatement.parse(HEADER + ROW).get(0));
        assertNotEquals(p.get("request_id"),
                FreedomStatement.parse(HEADER + ROW.replace("54321", "54322")).get(0).get("request_id"));
    }

    @Test public void sameMerchantAsInPushWithoutNumericSuffix() {
        var item = FreedomStatement.parse(HEADER + ROW.replace("LIDL 123", "Games.example.com 1234567890")).get(0);
        assertEquals("Games.example.com", item.get("merchant"));
        assertFalse(item.toString().contains("1234567890"));
    }

    @Test public void rejectsIncompleteStatements() {
        assertThrows(IllegalArgumentException.class, () -> FreedomStatement.parse(HEADER + ROW + ROW.replace("SRB", "???")));
        assertThrows(IllegalArgumentException.class, () -> FreedomStatement.parse("other document"));
    }
}
