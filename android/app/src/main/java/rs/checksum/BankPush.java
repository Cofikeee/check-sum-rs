package rs.checksum;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Accept only a merchant title plus an explicit debit, never arbitrary notification text. */
final class BankPush {
    private static final Pattern BLOCK = Pattern.compile(
            "(?iu)код|парол|подтверж|вход|безопасн|однораз|otp|passcode|password|verification|confirm|3[- ]?d secure"
            + "|перевод|пополн|возврат|отмен|отказ|отклон|недостаточ|снятие|комисс|конвертац|зачисл"
            + "|transfer|declin|cancel|refund|withdraw|denied|revers|failed|cashback|кешбэк|кэшбэк|банкомат");
    private static final Pattern DEBIT = Pattern.compile(
            "(?iu)^[-−–]\\s*([0-9]{1,3}(?:[, .][0-9]{3})*|[0-9]+)(?:[.,]([0-9]{2}))?\\s*"
            + "(RSD|KZT|EUR|USD|RUB|GBP|CHF|TRY|AED)(?:[.,:;\\s]|$)");
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?iu)\\d(?:[ -]?\\d){5,}|[*•]{2,}|https?://|@|\\||[\\r\\n]|баланс|balance|карта|карт[ые]|^freedom(?: bank| superapp)?$");

    // Freedom appends a ten-digit terminal/contact number to some domain
    // merchants. Strip it before privacy checks, storage and deduplication.
    private static final Pattern DOMAIN_SUFFIX = Pattern.compile(
            "(?i)^([a-z][a-z0-9-]*(?:\\.[a-z0-9-]+)*\\.[a-z]{2,24})[ \\u00a0\\u202f]+[0-9]{10}$");

    static String merchant(String raw) {
        Matcher match = DOMAIN_SUFFIX.matcher(raw);
        return match.matches() ? match.group(1) : raw;
    }

    static Map<String, String> parse(String bank, String title, String message, long timestamp) {
        if (title == null || message == null || timestamp <= 0 || title.length() > 120 || message.length() > 500)
            return null;
        String name = title.trim();
        String text = message.replace('\u00a0', ' ').replace('\u202f', ' ').trim();
        // Some system pushes use the app name as title and move the merchant to the first line.
        int newline = text.indexOf('\n');
        if (newline > 0 && !DEBIT.matcher(text).find()) {
            name = text.substring(0, newline).trim();
            text = text.substring(newline + 1).trim();
        }
        name = merchant(name);
        if (name.isEmpty() || name.length() > 120 || !name.codePoints().anyMatch(Character::isLetter)
                || BLOCK.matcher(title + " " + message).find() || SENSITIVE.matcher(name).find()) return null;
        Matcher match = DEBIT.matcher(text);
        if (!match.find()) return null;
        String units = match.group(1).replace(",", "").replace(".", "").replace(" ", "");
        if (units.length() > 12) return null;
        BigDecimal amount = new BigDecimal(units + "." + (match.group(2) == null ? "00" : match.group(2)));
        if (amount.signum() <= 0) return null;
        String currency = match.group(3).toUpperCase(java.util.Locale.ROOT);
        String day = Instant.ofEpochMilli(timestamp).atZone(ZoneId.of("Europe/Belgrade")).toLocalDate().toString();
        String key = String.join("|", "bank-push", bank, name, currency, amount.toPlainString(),
                Long.toString(timestamp / 1000));
        Map<String, String> result = new LinkedHashMap<>();
        result.put("request_id", UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString());
        result.put("purchased", day);
        result.put("merchant", name);
        result.put("amount", amount.toPlainString());
        result.put("currency", currency);
        result.put("source", "push");
        return result;
    }
}
