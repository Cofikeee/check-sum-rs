package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.function.Consumer;

import static rs.checksum.Ui.*;

/** List cards and a receipt dialog that stays open as the warehouse finishes processing. */
final class ReceiptView {
    private final Activity owner;
    private final Ui ui;
    private final Consumer<JSONObject> delete, edit;
    private final Consumer<PriceLinks.Line> prices;
    private final Runnable queue, duplicates;
    private AlertDialog dialog;
    private ScrollView scroll;
    private JSONObject receipt;
    private boolean original;
    private long highlighted;

    ReceiptView(Activity owner, Ui ui, Consumer<JSONObject> delete,
                Consumer<JSONObject> edit, Runnable queue, Runnable duplicates, Consumer<PriceLinks.Line> prices) {
        this.prices = prices;
        this.edit = edit;
        this.queue = queue;
        this.duplicates = duplicates;
        this.owner = owner;
        this.ui = ui;
        this.delete = delete;
    }

    /** Rebind the same labels while the history scrolls. */
    final class Card {
        private final LinearLayout card, products;
        private final TextView shop, amount, preview, extra, metadata, pending;

        Card(LinearLayout parent) {
            card = ui.card(parent, ui.surface);
            LinearLayout header = ui.box(card, true);
            header.setGravity(Gravity.TOP);
            shop = ui.label(header, "", 16, ui.ink, true);
            ui.expand(shop);
            shop.setPadding(0, 0, ui.dp(8), 0);
            amount = ui.label(header, "", 15, ui.value, true);
            products = ui.box(card, true);
            products.setPadding(0, ui.dp(5), 0, 0);
            preview = ui.label(products, "", 14, ui.muted, false);
            ui.expand(preview);
            preview.setMaxLines(1);
            preview.setEllipsize(TextUtils.TruncateAt.END);
            extra = ui.label(products, "", 13, ui.value, true);
            ui.gap(card, 8);
            metadata = ui.label(card, "", 13, ui.muted, false);
            pending = ui.label(card, "В обработке", 13, ui.value, true);
            pending.setPadding(0, ui.dp(5), 0, 0);
        }

        void bind(JSONObject row) {
            shop.setText(name(row, "shop", "Без магазина", false));
            amount.setText(money(row.optString("amount")));
            JSONArray items = row.optJSONArray("items");
            int count = items == null ? 0 : items.length();
            products.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
            if (count > 0) {
                String text = name(items.optJSONObject(0), "name", "Товар", false);
                if (count > 1) text += ", " + name(items.optJSONObject(1), "name", "Товар", false);
                preview.setText(text);
                extra.setText(count > 2 ? "  +" + (count - 2) : "");
            }
            metadata.setText(caption(row));
            String status = text(row, "offline_status", row.optBoolean("possible_duplicate")
                    ? "Возможный дубль" : row.optBoolean("pending") ? "В обработке" : "");
            pending.setText(status);
            pending.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
            card.setOnClickListener(v -> show(row));
        }
    }

    private void pair(LinearLayout parent, String left, String right) {
        LinearLayout line = ui.box(parent, true);
        line.setGravity(Gravity.TOP);
        ui.expand(ui.label(line, left + "  ", 16, ui.ink, true));
        ui.label(line, right, 15, ui.value, true);
    }

    private static String text(JSONObject row, String key, String fallback) {
        if (row == null || row.isNull(key)) return fallback;
        String value = row.optString(key);
        return value.trim().isEmpty() ? fallback : value;
    }

    private static String name(JSONObject row, String key, String fallback, boolean original) {
        String clean = text(row, key, "");
        String source = text(row, key + "_source", "");
        if (original && !source.isEmpty()) return source;
        return !clean.isEmpty() ? clean : !source.isEmpty() ? source : fallback;
    }

    private static String caption(JSONObject row) { return caption(row, false); }

    private static String caption(JSONObject row, boolean original) {
        String time = name(row, "purchased", "", original).replace(' ', 'T');
        if (time.isEmpty() && row.has("offline_id")) {
            time = "Дата после проверки чека";
        } else if (time.length() >= 10) {
            try {
                // Older cached manual and bank entries include the import time.
                if (time.length() < 16 || row.optBoolean("manual") || row.optBoolean("bank")) {
                    time = LocalDate.parse(time.substring(0, 10)).format(DateTimeFormatter.ofPattern("dd.MM", RU));
                } else {
                    time = LocalDateTime.parse(time.substring(0, 16))
                            .format(DateTimeFormatter.ofPattern("dd.MM · HH:mm", RU));
                }
            } catch (DateTimeParseException ignored) {
                // Keep a non-standard timestamp from an older import readable.
                time = time.replace('T', ' ');
            }
        }
        String member = text(row, "member", "");
        return (row.optBoolean("refund") ? "Возврат · " : "") + time + (member.isEmpty() ? "" : "  ·  " + member)
                + (row.optBoolean("bank") ? "  ·  по карте" : row.optBoolean("manual") ? "  ·  вручную" : "");
    }

    private static String categoryLabel(JSONObject item) {
        String wide = text(item, "category_wide", "");
        String narrow = text(item, "category_narrow", "");
        if (wide.isEmpty() && narrow.isEmpty()) wide = category(item.optString("category"));
        return String.join("  ›  ", AnalyticsBreakdown.categoryPath(wide, narrow));
    }

    private static String quantityLabel(JSONObject item, boolean original) {
        String quantity = text(item, "quantity", "");
        if (quantity.isEmpty()) return "";
        try {
            quantity = new BigDecimal(quantity).stripTrailingZeros().toPlainString().replace('.', ',');
        } catch (NumberFormatException ignored) {
            // Keep a free-form quantity from an older receipt.
        }
        String unit = PriceText.saleUnit(text(item, "unit", ""));
        return quantity + (unit.isEmpty() ? "" : " " + unit)
                + (item.isNull("price") ? "" : " × " + money(name(item, "price", "", original)));
    }

    static JSONObject find(JSONObject history, JSONObject target) {
        return find(history, target.optBoolean("manual"), target.optLong("id"));
    }

    static JSONObject find(JSONObject history, boolean manual, long id) {
        JSONArray rows = history.optJSONArray("entries");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && row.optLong("id") == id && row.optBoolean("manual") == manual) return row;
        }
        return null;
    }

    void show(JSONObject row) {
        show(row, 0);
    }

    void show(JSONObject row, long itemId) {
        close();
        highlighted = itemId;
        receipt = row;
        original = false;
        scroll = new ScrollView(owner);
        dialog = new AlertDialog.Builder(owner).setView(scroll)
                .setNeutralButton("Как в чеке", null).setPositiveButton("Закрыть", null).show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            original = !original;
            render();
        });
        dialog.setOnDismissListener(d -> {
            if (dialog == d) {
                receipt = null;
                dialog = null;
                scroll = null;
            }
        });
        render();
    }

    void update(JSONObject history) {
        if (dialog == null || !dialog.isShowing()) return;
        JSONObject fresh = find(history, receipt);
        if (fresh == null) { close(); return; }
        if (fresh.toString().equals(receipt.toString())) return;
        receipt = fresh;
        render();
    }

    void close() {
        if (dialog != null) dialog.dismiss();
    }

    private int deleteColor() {
        return ui.dark ? 0xffef9494 : 0xffb34c50;
    }

    private void confirmDelete() {
        JSONObject target = receipt;
        String title = target.optBoolean("manual") ? "Удалить покупку?" : "Удалить чек?";
        String message = name(target, "shop", "Покупка", false) + " · " + money(target.optString("amount"))
                + "\n" + caption(target) + "\n\nПокупка исчезнет у всей семьи. Её можно вернуть из корзины в течение 30 дней.";
        if (target.optBoolean("linked_card")) message += " Отдельное списание по карте сохранится.";
        AlertDialog confirmation = new AlertDialog.Builder(owner)
                .setTitle(title).setMessage(message)
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить", (d, i) -> delete.accept(target)).show();
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(deleteColor());
    }

    private void render() {
        ScrollView viewport = scroll;
        int offset = viewport.getScrollY();
        boolean firstRender = viewport.getChildCount() == 0;
        viewport.removeAllViews();
        LinearLayout body = ui.box(viewport, false);
        ui.pad(body, 20, 20);
        LinearLayout header = ui.box(body, true);
        ui.expand(ui.label(header, name(receipt, "shop", "Покупка", original), 21, ui.ink, true));
        boolean local = !text(receipt, "offline_status", "").isEmpty();
        if (!local) {
            if (receipt.has("version")) ui.icon(header, R.drawable.ic_pen, "Изменить покупку", () -> {
                JSONObject target = receipt;
                close();
                edit.accept(target);
            });
            ui.icon(header, R.drawable.ic_delete, receipt.optBoolean("manual") ? "Удалить покупку" : "Удалить чек",
                    this::confirmDelete).setColorFilter(deleteColor());
        }
        ui.gap(body, 5);
        ui.label(body, caption(receipt, original), 14, ui.muted, false);
        if (local) {
            ui.gap(body, 8);
            ui.button(body, text(receipt, "offline_status", "Очередь"), false, () -> { close(); queue.run(); });
        } else if (receipt.optBoolean("possible_duplicate")) {
            ui.gap(body, 8);
            ui.button(body, "Проверить дубли", false, () -> { close(); duplicates.run(); });
        }
        if (receipt.optBoolean("linked_card"))
            ui.label(body, "Связано со списанием по карте", 13, ui.value, false);
        if (receipt.optBoolean("bank")) {
            ui.gap(body, 8);
            ui.label(body, ("push".equals(receipt.optString("bank_source")) ? "Уведомление" : "Freedom Bank")
                    + "  ·  " + receipt.optString("original_amount").replace('.', ',')
                    + " " + receipt.optString("original_currency"), 14, ui.value, true);
            if (!"RSD".equals(receipt.optString("original_currency")))
                ui.label(body, "Курс на " + receipt.optString("rate_date") + "  ·  "
                        + new BigDecimal(receipt.optString("rsd_rate")).setScale(6, java.math.RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString().replace('.', ',') + " RSD", 13, ui.muted, false);
        }
        boolean pending = receipt.optBoolean("pending");
        if (pending && !local) {
            ui.gap(body, 12);
            ui.label(body, "Покупка сохранена. Уточняем названия и категории…", 14, ui.value, true);
        }
        boolean hasOriginal = receipt.optLong("version") > 0 || !name(receipt, "shop", "", false).equals(name(receipt, "shop", "", true));
        boolean sourceRsd = original && !"EUR".equals(receipt.optString("currency_source"));
        JSONArray items = receipt.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            hasOriginal |= !name(item, "name", "", false).equals(name(item, "name", "", true));
            String title = name(item, "name", "Товар", original);
            long id = item.optLong("id");
            ui.gap(body, 8);
            LinearLayout row = ui.box(body, true);
            row.setMinimumHeight(ui.dp(48));
            LinearLayout labels = ui.box(row, false);
            ui.expand(labels);
            ui.pad(labels, 0, 5);
            pair(labels, title, money(name(item, "amount", "", sourceRsd)));
            String quantity = quantityLabel(item, sourceRsd);
            if (!quantity.isEmpty()) ui.label(labels, quantity, 13, ui.muted, false);
            if (!item.optBoolean("pending", pending) || !item.isNull("category_narrow")
                    || !item.isNull("category_wide"))
                ui.label(labels, categoryLabel(item), 13, ui.value, false);
            if (!local && !pending && id > 0 && item.optDouble("amount", 0) > 0
                    && (!receipt.optBoolean("bank") || receipt.optLong("version") > 0)) {
                PriceLinks.Line link = new PriceLinks.Line(receipt.optBoolean("manual"), receipt.optLong("id"), id);
                ui.label(row, "  ›", 21, ui.accent, true).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.setFocusable(true);
                row.setTooltipText("Цены · " + title);
                row.setOnClickListener(v -> prices.accept(link));
            }
            if (highlighted > 0 && highlighted == id) {
                ui.round(row, ui.secondary, 12);
                ui.pad(row, 8, 2);
                if (firstRender) row.post(() -> viewport.scrollTo(0, Math.max(0,
                        row.getTop() + body.getPaddingTop() - viewport.getHeight() / 3)));
            }
        }
        ui.gap(body, 20);
        pair(body, "Итого", money(name(receipt, "amount", "", sourceRsd)));
        if (!receipt.isNull("tax")) ui.label(body, "Налог по чеку  " + money(receipt.optString("tax")), 14, ui.muted, false);
        if (!receipt.isNull("payment")) {
            String payment = switch (receipt.optString("payment").toLowerCase(RU)) {
                case "cash", "gotovina", "готовина" -> "наличными";
                case "card", "kartica", "платна картица", "platna kartica" -> "картой";
                case "bank_transfer", "wire transfer" -> "переводом";
                default -> receipt.optString("payment");
            };
            ui.label(body, "Оплата  " + payment, 14, ui.muted, false);
        }
        if (!receipt.isNull("number")) ui.label(body, "№ " + receipt.optString("number"), 14, ui.muted, false);
        Button toggle = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        toggle.setVisibility(hasOriginal ? View.VISIBLE : View.GONE);
        toggle.setText(original ? "Чистовые" : "Как в чеке");
        restoreScroll(viewport, offset);
    }
}
