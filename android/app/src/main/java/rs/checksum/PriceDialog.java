package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import rs.checksum.PriceCatalogue.Group;
import rs.checksum.PriceCatalogue.Item;
import rs.checksum.PriceCatalogue.Point;
import rs.checksum.PriceCatalogue.Results;

import static rs.checksum.PriceText.*;
import static rs.checksum.Ui.money;

/** Inflation follows the selected month. The catalogue follows the server's as-of date. */
final class PriceDialog {
    private static final String[] SUMMARY = {"month", "previous", "current", "change", "common", "matched", "inflation"};
    private static final String CATALOGUE = "prices-catalogue-v1";
    private final Activity owner;
    private final Ui ui;
    private final FamilyApi api;
    private final ExecutorService executor;
    private final ReceiptView receipts;
    private PriceLinks.Line selected;
    private AlertDialog historySheet;
    private PriceReceipts receiptList;
    private AlertDialog dialog;
    private ScrollView scroll;
    private LinearLayout body;
    private TextView status;
    private View reload;
    private EditText query;
    private YearMonth month;
    private JSONObject report;
    private PriceCatalogue catalogue;
    private boolean all;
    private Comparison detail;
    private PriceReview review;
    private final Set<String> saving = new HashSet<>();
    private volatile int request;

    PriceDialog(Activity owner, Ui ui, FamilyApi api, ExecutorService executor, ReceiptView receipts) {
        this.owner = owner;
        this.ui = ui;
        this.api = api;
        this.executor = executor;
        this.receipts = receipts;
    }

    void show(YearMonth month, PriceLinks.Line selected, Runnable dismissed) {
        this.month = month;
        this.selected = selected;
        all = selected != null;
        LinearLayout panel = ui.box(null, false);
        LinearLayout bar = ui.box(panel, true);
        bar.setPadding(ui.dp(18), ui.dp(8), ui.dp(6), 0);
        ui.expand(ui.label(bar, "Цены", 22, ui.ink, true));
        reload = ui.icon(bar, R.drawable.ic_refresh, "Обновить цены", this::load);
        ui.icon(bar, R.drawable.ic_clear, "Закрыть", () -> dialog.dismiss());

        LinearLayout search = ui.box(panel, true);
        if (selected != null) search.setVisibility(View.GONE);
        ui.pad(search, 16, 0);
        query = ui.field(search, "Товар, группа, бренд, магазин",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ui.expand(query);
        View clear = ui.icon(search, R.drawable.ic_clear, "Сбросить поиск", () -> query.setText(""));
        clear.setVisibility(View.GONE);
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                clear.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
                if (report != null) render();
            }
        });
        status = ui.label(panel, "", 13, ui.muted, false);
        ui.pad(status, 18, 6);
        scroll = new ScrollView(owner);
        panel.addView(scroll, -1, -2);
        scroll.setBackgroundColor(ui.paper);
        body = ui.box(scroll, false);
        body.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(12));
        dialog = new AlertDialog.Builder(owner).setView(panel).create();
        dialog.setOnDismissListener(d -> dismissed.run());
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();
        load();
    }

    void close() {
        receipts.close();
        if (receiptList != null) receiptList.close();
        if (historySheet != null) historySheet.dismiss();
        if (review != null) review.dialog.dismiss();
        if (detail != null) detail.sheet.dismiss();
        dialog.dismiss();
    }

    private void load() {
        int ticket = ++request;
        reload.setEnabled(false);
        status.setVisibility(View.VISIBLE);
        status.setText("Обновляем цены…");
        boolean first = report == null;
        executor.execute(() -> {
            OfflineStore store = new OfflineStore(owner, api);
            String key = "prices-summary-v1-" + month;
            if (first) {
                try {
                    JSONObject history = store.read(CATALOGUE);
                    JSONObject cached = store.read(key);
                    // Older versions have the same inflation summary but incompatible product histories.
                    if (cached == null) cached = store.read("prices-" + month);
                    if (history != null || cached != null) {
                        if (cached == null) cached = new JSONObject().put("month", month.toString());
                        display(ticket, cached, history == null ? null : PriceCatalogue.read(history),
                                "Сохранённые цены · обновляем…", false);
                    }
                } catch (Exception ignored) {
                    // A failed cache read must not prevent the online request.
                }
            }
            try {
                JSONObject fresh = api.request("prices?month=" + month + "&compare=true&include_hidden=true", null);
                if (!month.toString().equals(fresh.optString("month")) || fresh.optJSONObject("previous") == null
                        || fresh.optJSONObject("current") == null) throw new IllegalArgumentException();
                PriceCatalogue prices = PriceCatalogue.read(fresh);
                JSONObject summary = new JSONObject(fresh, SUMMARY);
                if (ticket != request) return;
                String message = fresh.optBoolean("pending") ? "Последние изменения ещё обрабатываются." : "";
                try {
                    // One catalogue for all months. Do not replace the old products cache.
                    store.write(CATALOGUE, new JSONObject(fresh, new String[]{"as_of", "catalogue"}));
                    store.write(key, summary);
                } catch (Exception ignored) {
                    message = "Не удалось сохранить цены для работы без сети.";
                }
                display(ticket, summary, prices, message, true);
            } catch (Exception failure) {
                owner.runOnUiThread(() -> {
                    if (!active() || ticket != request) return;
                    reload.setEnabled(true);
                    boolean missing = selected != null && (catalogue == null || catalogue.links.find(selected) == null);
                    status.setText(report == null || missing ? "Не удалось загрузить цены. Нажми «Обновить»."
                            : "Не удалось обновить цены. Показаны сохранённые данные.");
                });
            }
        });
    }

    private boolean active() {
        return !owner.isDestroyed() && !owner.isFinishing() && dialog.isShowing();
    }

    private void display(int ticket, JSONObject data, PriceCatalogue prices, String message, boolean fresh) {
        owner.runOnUiThread(() -> {
            if (!active() || ticket != request) return;
            int offset = scroll.getScrollY();
            report = data;
            catalogue = prices;
            reload.setEnabled(fresh);
            status.setText(message);
            status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
            render();
            Ui.restoreScroll(scroll, offset);
            if (detail != null) detail.render();
            if (review != null && prices != null) review.refresh(prices);
            if (receiptList != null && prices != null) receiptList.refresh(prices.links);
        });
    }

    private void render() {
        scroll.scrollTo(0, 0);
        body.removeAllViews();
        if (selected != null) {
            PriceLinks.Selection match = catalogue == null ? null : catalogue.links.find(selected);
            if (match != null) {
                product(ui.card(body, ui.surface), match.item(), match.point().price() == null, match.point());
            } else if (reload.isEnabled()) {
                ui.label(ui.card(body, ui.surface), "Этой позиции пока нет в ценах. Обнови после обработки чека.",
                        15, ui.muted, false);
            }
            return;
        }
        String filter = query.getText().toString().trim();
        if (filter.isEmpty()) comparison();
        LinearLayout card = ui.card(body, ui.surface);
        ui.label(card, "Сравнение цен", 17, ui.ink, true);
        if (catalogue == null) {
            ui.label(card, "Для первой загрузки справочника нужна сеть.", 14, ui.muted, false);
            return;
        }
        ui.label(card, "Данные на " + date(catalogue.asOf), 13, ui.muted, false);
        periodChoice(card);
        Results results = catalogue.find(all, filter);
        reviewActions(card, null, results.unknown().size(), results.hiddenCount());
        if (results.groups().isEmpty()) {
            ui.gap(card, 10);
            String message = all ? "Нет подходящих товаров для сравнения."
                    : "За 90 дней совпадений нет. Проверь всю историю.";
            if (!results.unknown().isEmpty()) message = "Для сравнения уточни данные товаров.";
            ui.label(card, message, 14, ui.muted, false);
            return;
        }
        results(card, results.groups(), 0);
    }

    private void periodChoice(LinearLayout card) {
        ui.gap(card, 8);
        toggle(card, "90 дней", "Всё время", all, value -> {
            int offset = scroll.getScrollY();
            all = value;
            render();
            Ui.restoreScroll(scroll, offset);
            if (detail != null) detail.render();
        });
    }

    private void toggle(LinearLayout card, String left, String right, boolean second, Consumer<Boolean> change) {
        LinearLayout bar = ui.box(card, true);
        ui.round(bar, ui.paper, 14);
        ui.pad(bar, 3, 3);
        for (int i = 0; i < 2; i++) {
            boolean selected = i == (second ? 1 : 0);
            TextView tab = ui.label(bar, i == 0 ? left : right, 14, selected ? Ui.WHITE : ui.muted, true);
            ui.expand(tab);
            tab.setGravity(Gravity.CENTER);
            tab.setMinimumHeight(ui.dp(44));
            tab.setSelected(selected);
            tab.setFocusable(true);
            if (selected) ui.round(tab, ui.primary, 12);
            else tab.setOnClickListener(v -> change.accept(!second));
        }
    }

    private void results(LinearLayout card, List<Group> hits, int start) {
        int end = Math.min(start + 10, hits.size());
        for (int i = start; i < end; i++) {
            Group group = hits.get(i);
            BigDecimal lowest = group.items.get(0).last().price();
            LinearLayout row = line(card);
            LinearLayout labels = ui.box(row, false);
            ui.expand(labels);
            ui.label(labels, group.title + (group.manual ? " · группа" : ""), 15, ui.ink, true);
            ui.label(labels, variants(group.items.size()) + " · " + (group.items.size() > 1 ? "от " : "")
                    + money(lowest.toPlainString()) + "/" + group.items.get(0).priceUnit(), 13, ui.muted, false);
            ui.label(row, "  ›", 22, ui.accent, false);
            row.setFocusable(true);
            row.setOnClickListener(v -> open(group));
        }
        if (end < hits.size()) more(card, () -> results(card, hits, end));
    }

    private void comparison() {
        JSONObject old = report.optJSONObject("previous");
        JSONObject now = report.optJSONObject("current");
        JSONObject change = report.optJSONObject("change");
        LinearLayout card = ui.card(body, ui.surface);
        ui.label(card, "Личная инфляция", 17, ui.ink, true);
        if (now == null || old == null) {
            ui.label(card, "Для этого месяца сравнение ещё не загружено.", 15, ui.muted, false);
            return;
        }
        ui.label(card, period(now.optString("end")) + " к " + period(old.optString("end")), 13, ui.muted, false);
        ui.gap(card, 7);
        if (change == null) {
            ui.label(card, "Для сравнения нужны покупки в обоих периодах.", 15, ui.muted, false);
            return;
        }
        if (report.isNull("inflation")) {
            ui.label(card, "В этих периодах нет общих товаров с известной ценой за единицу.", 15, ui.muted, false);
        } else {
            ui.label(card, percent(report.optString("inflation"), true), 29, ui.value, true);
            TextView list = ui.label(card, "Общих товаров · " + report.optInt("common") + "  ›", 15, ui.accent, true);
            ui.pad(list, 0, 10);
            list.setFocusable(true);
            list.setOnClickListener(v -> matchedProducts());
            ui.label(card, "Доля в расходах · " + percent(old.optString("coverage"), false)
                    + " → " + percent(now.optString("coverage"), false), 13, ui.muted, false);
        }
        ui.gap(card, 17);
        ui.label(card, "Изменение расходов", 17, ui.ink, true);
        ui.label(card, signed(change.optString("total")), 22, ui.value, true);
        ui.label(card, money(old.optString("total")) + " → " + money(now.optString("total")), 13, ui.muted, false);
        if (!change.isNull("price")) {
            effect(card, "Цены", change.optString("price"));
            effect(card, "Количество", change.optString("quantity"));
        }
        effect(card, "Состав корзины", change.optString("basket"));
        if (change.optDouble("other") != 0) effect(card, "Без сопоставимой цены", change.optString("other"));
        TextView help = ui.label(card, "Как считаем", 14, ui.accent, true);
        ui.pad(help, 0, 14);
        help.setFocusable(true);
        help.setOnClickListener(v -> new AlertDialog.Builder(owner).setTitle("Как считаем")
                .setMessage("Сравниваем выбранный месяц с предыдущим. В текущем месяце берём одинаковое число дней.\n\n"
                        + "Общие товары куплены в обоих периодах. Сопоставляем название и единицу, учитываем фасовку. Доля показывает, сколько на них потратили из всех положительных сумм.\n\n"
                        + "Цены и инфляция показывают, насколько изменилась бы стоимость прежнего количества этих товаров по новым средним ценам.\n\n"
                        + "Количество оцениваем по новым ценам. Состав корзины — разница по товарам, которые покупали только в одном периоде.\n\n"
                        + "Отдельно учитываем списания без товара, возвраты, неизвестные единицы и разницу с итогом чека.")
                .setPositiveButton("Понятно", null).show());
    }

    private void matchedProducts() {
        ScrollView viewport = new ScrollView(owner);
        LinearLayout card = ui.box(viewport, false);
        ui.pad(card, 18, 12);
        ui.label(card, "Средняя цена за единицу в прошлом и выбранном периодах", 14, ui.muted, false);
        JSONArray matched = report.optJSONArray("matched");
        matchedRows(card, matched, 0);
        new AlertDialog.Builder(owner).setTitle("Общие товары").setView(viewport)
                .setPositiveButton("Закрыть", null).show();
    }

    private void matchedRows(LinearLayout card, JSONArray matched, int start) {
        int end = Math.min(start + 10, matched.length());
        for (int i = start; i < end; i++) {
            JSONObject item = matched.optJSONObject(i);
            LinearLayout line = line(card);
            LinearLayout labels = ui.box(line, false);
            ui.label(labels, item.optString("name") + " · " + unit(item.optString("unit")), 15, ui.ink, true);
            ui.label(labels, money(item.optString("previous")) + " → " + money(item.optString("current")),
                    14, ui.muted, false);
        }
        if (end < matched.length()) more(card, () -> matchedRows(card, matched, end));
    }

    private void effect(LinearLayout card, String label, String amount) {
        ui.gap(card, 8);
        LinearLayout row = ui.box(card, true);
        ui.expand(ui.label(row, label + "  ", 14, ui.muted, false));
        ui.label(row, signed(amount), 14, ui.ink, true);
    }

    private LinearLayout line(LinearLayout card) {
        ui.gap(card, 7);
        View divider = new View(owner);
        divider.setBackgroundColor(ui.divider);
        card.addView(divider, -1, 1);
        LinearLayout line = ui.box(card, true);
        line.setPadding(0, ui.dp(9), 0, ui.dp(3));
        line.setMinimumHeight(ui.dp(48));
        return line;
    }

    private void more(LinearLayout card, Runnable action) {
        TextView next = ui.label(card, "Показать ещё", 15, ui.accent, true);
        ui.pad(next, 0, 14);
        next.setFocusable(true);
        next.setOnClickListener(v -> {
            card.removeView(next);
            action.run();
        });
    }

    private void open(Group group) {
        owner.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(), 0);
        detail = new Comparison(group);
        detail.render();
    }

    private void reviewActions(LinearLayout card, Group group, int pending, int hidden) {
        if (pending == 0 && hidden == 0) return;
        LinearLayout row = group == null ? line(card) : ui.box(card, true);
        // Keep the full row height tappable, including the padding and trailing chevron.
        row.setPadding(0, 0, 0, 0);
        String title = (group == null ? "Уточнить · " : "Уточнить фасовку · ") + pending;
        TextView action = ui.label(row, title, group == null ? 15 : 14, ui.accent, true);
        ui.expand(action);
        action.setGravity(Gravity.CENTER_VERTICAL);
        action.setMinimumHeight(ui.dp(48));
        if (group == null) action.setPadding(0, ui.dp(9), 0, ui.dp(3));
        action.setFocusable(true);
        action.setOnClickListener(v -> openReview(group, false));

        LinearLayout end = ui.box(row, true);
        end.setMinimumHeight(ui.dp(48));
        if (group == null) end.setPadding(0, ui.dp(9), 0, ui.dp(3));
        if (hidden > 0) {
            ui.label(end, "Скрытые · " + hidden + "  ", 13, ui.muted, false);
            end.setFocusable(true);
            end.setOnClickListener(v -> openReview(group, true));
        } else {
            end.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            end.setOnClickListener(v -> action.performClick());
        }
        ui.label(end, "›", 22, ui.accent, false).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private void openReview(Group group, boolean hidden) {
        owner.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(), 0);
        String initial = group == null ? query.getText().toString() : "";
        PriceReview page = new PriceReview(owner, ui, catalogue, group, all, hidden, initial, saving,
                item -> new PriceEditor(owner, ui, api, executor).show(item, catalogue, () -> {
                    if (active()) load();
                }), this::visibility, this::showReceipts);
        review = page;
        page.dialog.setOnDismissListener(d -> {
            if (review == page) review = null;
        });
    }

    private void visibility(Item item, boolean hidden) {
        String key = item.key();
        if (!saving.add(key)) return;
        if (review != null) review.refresh(catalogue);
        executor.execute(() -> {
            boolean saved = false;
            OffsetDateTime hiddenAt = null;
            String error = null;
            try {
                OfflineStore store = new OfflineStore(owner, api);
                if (!store.active()) throw new FamilyApi.Failure("Подключение изменилось");
                JSONObject body = new JSONObject().put("key", key).put("hidden", hidden);
                JSONObject result = api.request("prices/visibility", body);
                if (!key.equals(result.getString("key")) || result.getBoolean("hidden") != hidden)
                    throw new FamilyApi.Failure("Изменение не подтверждено");
                if (hidden) hiddenAt = PriceCatalogue.readHiddenAt(result);
                saved = true;
                store.updateVisibility(CATALOGUE, key, hidden, hiddenAt);
            } catch (Exception failure) {
                if (saved) error = "Изменение сохранено. Обнови цены перед работой без сети.";
                else if (failure instanceof FamilyApi.Failure e && e.status == 409) error = e.getMessage();
                else error = "Не удалось подтвердить изменение. Проверь сеть и обнови цены.";
            }
            boolean confirmed = saved;
            OffsetDateTime confirmedAt = hiddenAt;
            String message = error;
            owner.runOnUiThread(() -> {
                saving.remove(key);
                if (!active() || !api.active(BankListener.prefs(owner))) return;
                if (confirmed) {
                    catalogue.setHidden(key, hidden, confirmedAt);
                    int offset = scroll.getScrollY();
                    render();
                    Ui.restoreScroll(scroll, offset);
                    if (detail != null) detail.render();
                }
                if (review != null) review.refresh(catalogue);
                if (message != null) Toast.makeText(owner, message, Toast.LENGTH_LONG).show();
                // A catalogue fetch started before the write might return stale visibility.
                if (!confirmed || !reload.isEnabled()) load();
            });
        });
    }


    private final class Comparison {
        final Group selection;
        final ScrollView viewport = new ScrollView(owner);
        final LinearLayout panel = ui.box(viewport, false);
        final AlertDialog sheet;
        String brand, shop;
        boolean pack;

        Comparison(Group group) {
            selection = group;
            viewport.setBackgroundColor(ui.paper);
            panel.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(10));
            sheet = new AlertDialog.Builder(owner).setView(viewport).setPositiveButton("Закрыть", null).show();
            sheet.setOnDismissListener(d -> { if (detail == this) detail = null; });
        }

        void render() {
            viewport.scrollTo(0, 0);
            panel.removeAllViews();
            LinearLayout card = ui.card(panel, ui.surface);
            ui.label(card, selection.title, 19, ui.ink, true);
            ui.label(card, "Последняя покупка каждого варианта", 13, ui.muted, false);
            periodChoice(card);
            reviewActions(card, selection, catalogue.incomplete(selection, all).size(),
                    catalogue.review(selection, all, "", true, null).size());
            List<Item> items = catalogue.items(selection, all);
            if (items.isEmpty()) {
                empty(card);
                return;
            }
            boolean packaged = false, measured = false;
            Set<String> brands = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            Set<String> shops = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (Item item : items) {
                brands.add(item.brand());
                shops.add(item.shop());
                if (item.measured()) measured = true;
                else if (item.last().packPrice() != null) packaged = true;
            }
            if (brand != null && !brands.contains(brand)) brand = null;
            if (shop != null && !shops.contains(shop)) shop = null;
            if (packaged) {
                ui.gap(card, 5);
                toggle(card, "За " + items.get(0).priceUnit(), "За упаковку", pack, value -> {
                    pack = value;
                    render();
                });
            } else pack = false;
            if (brands.size() > 1 || shops.size() > 1) {
                LinearLayout filters = ui.box(card, true);
                if (brands.size() > 1) filter(filters, brands, "Все бренды", "Без бренда", brand, s -> brand = s);
                if (shops.size() > 1) filter(filters, shops, "Все магазины", "Без магазина", shop, s -> shop = s);
            }
            if (pack && measured) {
                ui.gap(card, 6);
                ui.label(card, "Только товары в упаковках", 13, ui.muted, false);
            }
            List<Item> ranked = PriceCatalogue.rank(items, brand, shop, pack);
            if (ranked.isEmpty()) {
                ui.gap(card, 6);
                ui.label(card, "Нет вариантов с такими фильтрами.", 14, ui.muted, false);
            } else rows(ranked, 0);
        }

        private void empty(LinearLayout card) {
            ui.gap(card, 8);
            ui.label(card, "За этот период нет подходящих товаров.", 14, ui.muted, false);
        }

        private void filter(LinearLayout bar, Set<String> options, String any, String empty,
                            String current, Consumer<String> change) {
            List<String> values = new ArrayList<>(options);
            String[] labels = new String[values.size() + 1];
            labels[0] = any;
            int checked = 0;
            for (int i = 0; i < values.size(); i++) {
                String value = values.get(i);
                labels[i + 1] = value.isEmpty() ? empty : value;
                if (value.equalsIgnoreCase(current)) checked = i + 1;
            }
            int selected = checked;
            TextView button = ui.label(bar, labels[selected] + " ▾", 14, ui.accent, true);
            ui.expand(button);
            button.setGravity(Gravity.CENTER);
            button.setMinimumHeight(ui.dp(48));
            button.setFocusable(true);
            button.setOnClickListener(v -> new AlertDialog.Builder(owner)
                    .setSingleChoiceItems(labels, selected, (d, i) -> {
                        d.dismiss();
                        change.accept(i == 0 ? null : values.get(i - 1));
                        render();
                    }).setNegativeButton("Отмена", null).show());
        }

        private void rows(List<Item> items, int start) {
            int end = Math.min(start + 10, items.size());
            for (int i = start; i < end; i++) {
                Item item = items.get(i);
                LinearLayout card = ui.card(panel, ui.surface);
                ui.pad(card, 15, 11);
                BigDecimal amount = item.last().amount(pack);
                boolean best = items.size() > 1 && amount.compareTo(items.get(0).last().amount(pack)) == 0;
                if (best) {
                    TextView badge = ui.label(card, "Лучшая цена", 12, ui.accent, true);
                    badge.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
                    ui.round(badge, ui.secondary, 9);
                    ui.pad(badge, 9, 4);
                    ui.gap(card, 4);
                }
                LinearLayout top = ui.box(card, true);
                ui.expand(ui.label(top, money(amount.toPlainString()) + "/" + (pack ? "уп." : item.priceUnit()),
                        20, best ? ui.accent : ui.ink, true));
                ui.icon(top, R.drawable.ic_pen, "Изменить · " + item.name(), () -> edit(item));
                ui.label(card, item.description(), 15, ui.ink, true);
                if (selection.manual)
                    ui.label(card, item.kind(), 13, ui.muted, false);
                BigDecimal baseSize = item.last().per100g() ? BigDecimal.valueOf(1, 1) : BigDecimal.ONE;
                if (!item.measured() && item.size().compareTo(baseSize) != 0) {
                    BigDecimal other = item.last().amount(!pack);
                    if (other != null)
                        ui.label(card, money(other.toPlainString()) + "/" + (pack ? item.priceUnit() : "уп."),
                                13, ui.muted, false);
                }
                if (items.size() > 1) {
                    BigDecimal highest = items.get(items.size() - 1).last().amount(pack);
                    priceBar(card, amount, highest, best);
                }
                LinearLayout bottom = ui.box(card, true);
                ui.expand(ui.label(bottom, date(item.last().date()), 13, ui.muted, false));
                receiptButton(bottom, item);
                TextView history = ui.label(bottom, "История  ›", 14, ui.accent, true);
                history.setGravity(Gravity.CENTER_VERTICAL);
                history.setMinimumHeight(ui.dp(44));
                history.setFocusable(true);
                history.setOnClickListener(v -> history(item, pack));
                card.setFocusable(true);
                card.setOnClickListener(v -> {
                    if (catalogue.links.count(item) > 0) showReceipts(item);
                    else history(item, pack);
                });
            }
            if (end < items.size()) more(panel, () -> rows(items, end));
        }

        private void priceBar(LinearLayout card, BigDecimal amount, BigDecimal highest, boolean best) {
            if (highest.signum() <= 0) return;
            float fraction = amount.divide(highest, 5, java.math.RoundingMode.HALF_UP).floatValue();
            ui.gap(card, 9);
            LinearLayout track = ui.box(card, true);
            track.setLayoutParams(new LinearLayout.LayoutParams(-1, ui.dp(4)));
            track.setWeightSum(1f);
            ui.round(track, ui.divider, 4);
            View fill = new View(owner);
            ui.round(fill, best ? ui.accent : ui.muted, 4);
            track.addView(fill, new LinearLayout.LayoutParams(0, -1, fraction));
        }

        private void edit(Item item) {
            new PriceEditor(owner, ui, api, executor).show(item, catalogue, () -> {
                if (!active()) return;
                sheet.dismiss();
                load();
            });
        }
    }

    private void receiptButton(LinearLayout parent, Item item) {
        int count = catalogue.links.count(item);
        if (count == 0) return;
        TextView button = ui.label(parent, owner.getString(R.string.product_receipts, count), 14, ui.accent, true);
        button.setPadding(0, 0, ui.dp(16), 0);
        button.setGravity(Gravity.CENTER_VERTICAL);
        button.setMinimumHeight(ui.dp(48));
        button.setFocusable(true);
        button.setOnClickListener(v -> showReceipts(item));
    }

    private void showReceipts(Item item) {
        receiptList = new PriceReceipts(owner, ui, api, executor, receipts, item);
        receiptList.refresh(catalogue.links);
    }

    private void history(Item item, boolean pack) {
        ScrollView viewport = new ScrollView(owner);
        LinearLayout card = ui.box(viewport, false);
        ui.pad(card, 18, 12);
        product(card, item, pack, null);
        historySheet = new AlertDialog.Builder(owner).setView(viewport).setPositiveButton("Закрыть", null).show();
    }

    private void product(LinearLayout card, Item item, boolean pack, Point selectedPoint) {
        LinearLayout header = ui.box(card, true);
        ui.expand(ui.label(header, item.name(), 17, ui.ink, true));
        if (selectedPoint != null) {
            ui.icon(header, R.drawable.ic_pen, "Изменить · " + item.name(),
                    () -> new PriceEditor(owner, ui, api, executor).show(item, catalogue, this::load));
        }
        ui.label(card, item.description(false), 14, ui.muted, false);
        if (selectedPoint != null && selectedPoint.amount(pack) != null) {
            ui.gap(card, 10);
            ui.label(card, "В этом чеке · " + date(selectedPoint.date()), 13, ui.muted, false);
            ui.label(card, money(selectedPoint.amount(pack).toPlainString()) + "/"
                    + (pack ? "уп." : item.priceUnit()), 20, ui.accent, true);
        }
        if (!item.comparable()) ui.label(card, item.missing(), 14, ui.value, true);
        LinearLayout actions = ui.box(card, true);
        receiptButton(actions, item);
        if (selectedPoint != null && item.comparable()) {
            TextView compare = ui.label(actions, "Сравнить  ›", 14, ui.accent, true);
            compare.setGravity(Gravity.CENTER_VERTICAL);
            compare.setMinimumHeight(ui.dp(48));
            compare.setFocusable(true);
            compare.setOnClickListener(v -> open(new Group(item)));
        }
        if (item.last().amount(pack) == null) return;
        ui.gap(card, 10);
        ui.label(card, "За " + (pack ? "упаковку" : item.priceUnit()) + " · всё время", 15, ui.ink, true);
        List<Point> points = new ArrayList<>();
        for (Point point : item.history()) if (point.amount(pack) != null) points.add(point);
        if (points.size() > 1) {
            ui.gap(card, 10);
            card.addView(new PriceChart(owner, ui, points, pack), -1, ui.dp(140));
        }
        historyRows(card, points, pack, points.size() - 1);
    }

    private void historyRows(LinearLayout card, List<Point> points, boolean pack, int start) {
        int end = Math.max(-1, start - 10);
        for (int i = start; i > end; i--) {
            Point point = points.get(i);
            LinearLayout row = line(card);
            ui.expand(ui.label(row, date(point.date()), 14, ui.muted, false));
            ui.label(row, money(point.amount(pack).toPlainString()), 15, ui.value, true);
        }
        if (end >= 0) more(card, () -> historyRows(card, points, pack, end));
    }
}
