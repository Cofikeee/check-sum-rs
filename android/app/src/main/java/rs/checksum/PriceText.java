package rs.checksum;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;

/** Keep user-entered Cyrillic, Latin and unaccented Serbian searches interchangeable. */
final class PriceText {
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final String CYRILLIC = "АБВГДЕЖЗИЈКЛМНОПРСТУФХЦЧШ";
    private static final String LATIN = "ABVGDEZZIJKLMNOPRSTUFHCCS";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yy");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMM yyyy", Ui.RU);

    static String search(String text) {
        String normalized = Normalizer.normalize(text.toUpperCase(Locale.ROOT), Normalizer.Form.NFD);
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            int index = CYRILLIC.indexOf(c);
            if (index >= 0) result.append(LATIN.charAt(index));
            else if (c == 'Đ' || c == 'Ђ') result.append('D');
            else if (c == 'Љ') result.append("LJ");
            else if (c == 'Њ') result.append("NJ");
            else if (c == 'Ћ') result.append('C');
            else if (c == 'Џ') result.append("DZ");
            else result.append(c);
        }
        return SEPARATORS.matcher(result).replaceAll("");
    }

    static String date(String day) {
        return date(LocalDate.parse(day));
    }

    static String date(LocalDate day) {
        return day.format(DAY);
    }

    static String size(BigDecimal value, String key) {
        boolean small = !key.equals("pcs") && value.compareTo(BigDecimal.ONE) < 0;
        String label = small ? (key.equals("kg") ? "г" : "мл") : unit(key);
        BigDecimal amount = small ? value.movePointRight(3) : value;
        return amount.stripTrailingZeros().toPlainString().replace('.', ',') + " " + label;
    }

    static String variants(int count) {
        int digit = count % 10;
        if (count % 100 >= 11 && count % 100 <= 14) return count + " вариантов";
        if (digit == 1) return count + " вариант";
        return count + (digit >= 2 && digit <= 4 ? " варианта" : " вариантов");
    }

    static String period(String end) {
        LocalDate day = LocalDate.parse(end);
        return (day.getDayOfMonth() == 1 ? "1" : "1–" + day.getDayOfMonth()) + " " + day.format(MONTH);
    }

    static String saleUnit(String key) {
        return switch (key.toLowerCase(Locale.ROOT)) {
            case "pcs", "kom", "ком", "pc", "komada" -> "шт.";
            case "g", "gr" -> "г";
            case "kg" -> "кг";
            case "l", "lit" -> "л";
            case "ml" -> "мл";
            case "dl" -> "дл";
            case "cl" -> "сл";
            case "pack", "pak", "paket" -> "уп.";
            case "set" -> "набор";
            case "m" -> "м";
            default -> key;
        };
    }

    static String unit(String key) {
        return switch (key) {
            case "kg" -> "кг";
            case "l" -> "л";
            default -> "шт.";
        };
    }

    static String signed(String amount) {
        return (new BigDecimal(amount).signum() > 0 ? "+" : "") + Ui.money(amount);
    }

    static String percent(String value, boolean signed) {
        if (value.equals("null") || value.isEmpty()) return "—";
        BigDecimal number = new BigDecimal(value);
        return (signed && number.signum() > 0 ? "+" : "")
                + number.stripTrailingZeros().toPlainString().replace('.', ',') + " %";
    }
}
