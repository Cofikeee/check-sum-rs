package rs.checksum;

import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

import static rs.checksum.Ui.*;

/** Horizontal pages share a stationary toolbar and actions. Each month scrolls independently. */
final class MonthPager extends RecyclerView.Adapter<MonthPager.Page> {
    private static final YearMonth FIRST = YearMonth.of(1, 1);
    private static final int COUNT = 9999 * 12;
    private static final DateTimeFormatter TITLE = DateTimeFormatter.ofPattern("LLLL yyyy", RU);
    private final Ui ui;
    private final ReceiptView receipts;
    private final MonthCache<JSONObject> cache;
    private final Runnable chooseMonth;
    private final Runnable retry;
    private final Consumer<YearMonth> prices;
    private final ViewPager2 view;
    private final Set<Integer> deferred = new HashSet<>();
    private YearMonth failed;
    boolean summary, shops;

    MonthPager(LinearLayout root, Ui ui, ReceiptView receipts, MonthCache<JSONObject> cache,
               YearMonth initial, boolean summary, boolean shops, Consumer<YearMonth> select,
               Runnable chooseMonth, Runnable retry, Consumer<YearMonth> prices) {
        this.prices = prices;
        this.ui = ui;
        this.receipts = receipts;
        this.cache = cache;
        this.summary = summary;
        this.shops = shops;
        this.chooseMonth = chooseMonth;
        this.retry = retry;
        view = new ViewPager2(root.getContext());
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        view.setOffscreenPageLimit(1);
        view.setAdapter(this);
        view.setCurrentItem(position(initial), false);
        view.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override public void onPageSelected(int position) {
                select.accept(FIRST.plusMonths(position));
            }

            @Override public void onPageScrollStateChanged(int state) {
                if (state == ViewPager2.SCROLL_STATE_IDLE && !deferred.isEmpty()) {
                    // RecyclerView may still be in a layout callback at the end of a fling.
                    view.post(() -> {
                        for (int index : deferred) notifyItemChanged(index, "history");
                        deferred.clear();
                    });
                }
            }
        });
    }

    private static int position(YearMonth month) {
        return (int) ChronoUnit.MONTHS.between(FIRST, month);
    }

    void navigate(YearMonth target) {
        int index = position(target);
        if (index >= 0 && index < COUNT && view.isUserInputEnabled())
            view.setCurrentItem(index, Math.abs(index - view.getCurrentItem()) == 1);
    }

    void enable(boolean enabled) { view.setUserInputEnabled(enabled); }

    void update(YearMonth month, boolean error) {
        if (error) failed = month;
        else if (month.equals(failed)) failed = null;
        int index = position(month);
        if (index < 0 || index >= COUNT) return;
        // Never rebuild a neighbouring list while the finger is moving the pages.
        if (view.getScrollState() != ViewPager2.SCROLL_STATE_IDLE && index != view.getCurrentItem())
            deferred.add(index);
        else notifyItemChanged(index, "history");
    }

    void showHistory() {
        if (summary) toggle();
    }

    private void toggle() {
        if (!view.isUserInputEnabled()) return;
        summary = !summary;
        notifyItemRangeChanged(0, COUNT, "section");
    }

    @Override public int getItemCount() { return COUNT; }

    @Override public Page onCreateViewHolder(ViewGroup parent, int type) {
        RecyclerView list = new RecyclerView(parent.getContext());
        list.setLayoutParams(new ViewGroup.LayoutParams(-1, -1));
        list.setLayoutManager(new LinearLayoutManager(parent.getContext()));
        list.setItemAnimator(null);
        list.setPadding(ui.dp(18), 0, ui.dp(18), ui.dp(12));
        list.setClipToPadding(false);
        return new Page(list);
    }

    @Override public void onBindViewHolder(Page page, int position) {
        YearMonth month = FIRST.plusMonths(position);
        Rows rows = page.rows;
        boolean reset = !month.equals(rows.month) || rows.statistics != summary;
        int before = rows.getItemCount();
        rows.month = month;
        rows.statistics = summary;
        rows.history = cache.get(month);
        rows.entries = rows.history == null ? null : rows.history.optJSONArray("entries");
        int after = rows.getItemCount();
        rows.notifyItemRangeChanged(0, Math.min(before, after));
        if (before > after) rows.notifyItemRangeRemoved(after, before - after);
        if (before < after) rows.notifyItemRangeInserted(before, after - before);
        if (reset) ((RecyclerView) page.itemView).scrollToPosition(0);
    }

    final class Page extends RecyclerView.ViewHolder {
        final Rows rows = new Rows();

        Page(RecyclerView list) {
            super(list);
            list.setAdapter(rows);
        }
    }

    private static final int HEADER = 0, CONTENT = 1, RECEIPT = 2;

    private final class Rows extends RecyclerView.Adapter<Row> {
        final AnalyticsView analytics = new AnalyticsView(ui);
        YearMonth month;
        JSONObject history;
        JSONArray entries;
        boolean statistics;

        private boolean empty() { return entries == null || entries.length() == 0; }

        @Override public int getItemCount() {
            if (month == null) return 0;
            return statistics || empty() ? 2 : 1 + entries.length();
        }

        @Override public int getItemViewType(int index) {
            if (index == 0) return HEADER;
            return statistics || empty() ? CONTENT : RECEIPT;
        }

        @Override public Row onCreateViewHolder(ViewGroup parent, int type) {
            LinearLayout box = ui.box(null, false);
            box.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            return new Row(box, type == RECEIPT ? receipts.new Card(box) : null);
        }

        @Override public void onBindViewHolder(Row row, int index) {
            if (row.card != null) {
                row.card.bind(entries.optJSONObject(index - 1));
                return;
            }
            LinearLayout box = (LinearLayout) row.itemView;
            box.removeAllViews();
            if (index == 0) {
                header(box);
            } else if (history == null) {
                if (month.equals(failed)) {
                    LinearLayout error = ui.card(box, ui.surface);
                    ui.label(error, "Не удалось загрузить месяц", 17, ui.ink, true);
                    ui.gap(error, 10);
                    ui.button(error, "Повторить", false, retry);
                }
            } else if (empty()) {
                LinearLayout empty = ui.card(box, ui.surface);
                ui.label(empty, "За этот месяц покупок нет", 17, ui.ink, true);
                ui.gap(empty, 6);
                ui.label(empty, "Отсканируй QR-код или добавь покупку вручную.", 15, ui.muted, false);
            } else {
                analytics.render(box, history, shops, selected -> {
                    shops = selected;
                    MonthPager.this.notifyItemRangeChanged(0, COUNT, "tab");
                });
            }
        }

        private void header(LinearLayout box) {
            LinearLayout budget = ui.card(box, GREEN);
            LinearLayout period = ui.box(budget, true);
            ui.monthArrow(period, "‹", "Предыдущий месяц", () -> navigate(month.minusMonths(1)));
            String name = month.format(TITLE);
            TextView center = ui.label(period, name.substring(0, 1).toUpperCase(RU) + name.substring(1), 17, MINT, true);
            center.setGravity(Gravity.CENTER);
            ui.expand(center);
            center.setOnClickListener(v -> chooseMonth.run());
            ui.monthArrow(period, "›", "Следующий месяц", () -> navigate(month.plusMonths(1)));
            ui.label(budget, history == null ? "—" : money(history.optString("total")), 30, WHITE, true);
            String caption = history != null ? "Всего за месяц  ·  записей " + entries.length()
                    : month.equals(failed) ? "Данные недоступны" : "Загружаем покупки…";
            ui.label(budget, caption, 14, MINT, false);
            if (history != null && history.optBoolean("incomplete"))
                ui.label(budget, "Часть данных ещё не загружена", 13, WHITE, false);
            if (history != null && history.optBoolean("pending")) {
                ui.gap(budget, 8);
                ui.label(budget, "Обновляем названия и категории…", 13, WHITE, false);
            }
            ui.gap(box, 18);
            LinearLayout tabs = ui.box(box, true);
            ui.expand(ui.label(tabs, statistics ? "Расходы" : "История", 22, ui.ink, true));
            if (statistics) {
                ui.button(tabs, "Цены", false, () -> prices.accept(month));
                tabs.addView(new android.view.View(box.getContext()), ui.dp(6), 1);
            }
            ui.button(tabs, statistics ? "К чекам" : "Статистика", false, MonthPager.this::toggle);
        }
    }

    private static final class Row extends RecyclerView.ViewHolder {
        final ReceiptView.Card card;
        Row(LinearLayout box, ReceiptView.Card card) {
            super(box);
            this.card = card;
        }
    }
}
