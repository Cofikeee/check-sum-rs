package rs.checksum;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extract purchase fields only. No account, card, authorisation code or full payment text leaves the phone. */
final class FreedomStatement {
    private static final Pattern ACCOUNT = Pattern.compile("Счет\\s+(KZ[A-Z0-9]{18})\\b");
    private static final Pattern ROW = Pattern.compile(
            "(?m)^\\s*(\\d{2}\\.\\d{2}\\.\\d{4})\\s+(\\d+)\\s+([-−]?)[\\d ]+[.,]\\d{2}\\s+");
    private static final Pattern DATE = Pattern.compile("Дата транзакции:\\s*(\\d{2}\\.\\d{2}\\.\\d{4})");
    private static final Pattern AMOUNT = Pattern.compile("Сумма транзакции:\\s*([0-9 ]+(?:[.,]\\d{1,2})?)\\s*([A-Z]{3})\\b");
    private static final Pattern PURCHASE = Pattern.compile("Операция:\\s*Покупка\\b");
    private static final Pattern SHOP = Pattern.compile(
            "(?m)^[ \\t]*[^\\n\\\\]+\\\\[A-Z]{2,3}\\\\[^\\n\\\\]*\\\\([^\\n\\\\]+)");
    private static final DateTimeFormatter DAY =
            DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT);

    static List<Map<String, String>> parse(String raw) {
        String text = raw.replace('\u00a0', ' ').replace('\u202f', ' ').replace("\r", "");
        Matcher account = ACCOUNT.matcher(text);
        if (!text.contains("FREEDOM BANK") || !account.find() || !text.contains("Движение денег"))
            throw new IllegalArgumentException("Нужна выписка Freedom Bank с текстом операций");
        String accountId = account.group(1);
        List<Map<String, String>> result = new ArrayList<>();
        Matcher rows = ROW.matcher(text);
        boolean found = rows.find();
        int parsed = 0;
        while (found) {
            String document = rows.group(2);
            boolean debit = !rows.group(3).isEmpty();
            int start = rows.end();
            found = rows.find();
            String details = text.substring(start, found ? rows.start() : text.length());
            if (!PURCHASE.matcher(details).find()) continue;
            parsed++;
            if (!debit) continue;
            Matcher date = DATE.matcher(details), amount = AMOUNT.matcher(details), shop = SHOP.matcher(details);
            if (!date.find() || !amount.find() || !shop.find()) throw incomplete();
            LocalDate day = LocalDate.parse(date.group(1), DAY);
            BigDecimal value = new BigDecimal(amount.group(1).replace(" ", "").replace(',', '.'));
            String merchant = BankPush.merchant(shop.group(1).trim().replaceAll("\\s+", " "));
            if (merchant.isEmpty() || merchant.length() > 180 || value.signum() <= 0) throw incomplete();
            String key = "freedom|" + accountId + "|" + document + "|" + day;
            Map<String, String> item = new LinkedHashMap<>();
            item.put("request_id", UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString());
            item.put("purchased", day.toString());
            item.put("merchant", merchant);
            item.put("amount", value.toPlainString());
            item.put("currency", amount.group(2));
            result.add(item);
        }
        Matcher markers = PURCHASE.matcher(text);
        while (markers.find()) parsed--;
        if (parsed != 0) throw incomplete();
        return result;
    }

    private static IllegalArgumentException incomplete() {
        return new IllegalArgumentException("Не все покупки удалось прочитать. Импорт отменён");
    }
}
