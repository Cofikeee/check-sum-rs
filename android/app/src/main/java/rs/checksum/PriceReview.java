package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import rs.checksum.PriceCatalogue.Group;
import rs.checksum.PriceCatalogue.Item;
import rs.checksum.PriceCatalogue.Order;

/** One searchable list for all unresolved products or a single comparison group. */
final class PriceReview {
    private static final DateTimeFormatter HIDDEN_TIME = DateTimeFormatter.ofPattern("dd.MM.yy HH:mm", Ui.RU);
    private final Activity owner;
    private final SharedPreferences preferences;
    private final Ui ui;
    private final Group group;
    private final Consumer<Item> edit;
    private final Consumer<Item> receipts;
    private final BiConsumer<Item, Boolean> change;
    private final Set<String> saving;
    private final Rows adapter = new Rows();
    private final TextView title, period, sort, empty;
    private final EditText query;
    private final ListView list;
    private final Button switchList;
    final AlertDialog dialog;
    private PriceCatalogue catalogue;
    private List<Item> items = Collections.emptyList();
    private boolean all, hidden;
    private Order order;

    PriceReview(Activity owner, Ui ui, PriceCatalogue catalogue, Group group, boolean all, String initial,
                Set<String> saving, Consumer<Item> edit, BiConsumer<Item, Boolean> change, Consumer<Item> receipts) {
        this.owner = owner;
        preferences = owner.getSharedPreferences("appearance", Activity.MODE_PRIVATE);
        order = savedOrder();
        this.ui = ui;
        this.catalogue = catalogue;
        this.group = group;
        this.all = all;
        this.saving = saving;
        this.edit = edit;
        this.receipts = receipts;
        this.change = change;

        LinearLayout content = ui.box(null, false);
        LinearLayout header = ui.box(content, false);
        header.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), 0);
        title = ui.label(header, "", 19, ui.ink, true);
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        if (group != null) ui.label(header, group.title, 14, ui.muted, false);
        LinearLayout search = ui.box(header, true);
        query = ui.field(search, "Название или ключевые слова",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ui.expand(query);
        query.setText(initial);
        query.setSelection(initial.length());
        View clear = ui.icon(search, R.drawable.ic_clear, "Сбросить поиск", () -> query.setText(""));
        clear.setVisibility(initial.isEmpty() ? View.GONE : View.VISIBLE);
        LinearLayout controls = ui.box(header, true);
        period = control(controls, this::choosePeriod);
        sort = control(controls, this::chooseOrder);
        sort.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        ui.expand(sort);

        FrameLayout area = new FrameLayout(owner);
        content.addView(area, new LinearLayout.LayoutParams(-1, 0, 1));
        area.setBackgroundColor(ui.paper);
        list = new ListView(owner);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setClipToPadding(false);
        list.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(10));
        area.addView(list, -1, -1);
        empty = new TextView(owner);
        empty.setTextColor(ui.muted);
        empty.setTextSize(15);
        empty.setGravity(Gravity.CENTER);
        ui.pad(empty, 18, 34);
        area.addView(empty, -1, -1);
        list.setEmptyView(empty);
        list.setAdapter(adapter);

        dialog = new AlertDialog.Builder(owner).setView(content)
                .setNegativeButton("Скрытые", null).setPositiveButton("Закрыть", null).create();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();
        switchList = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        switchList.setAllCaps(false);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setAllCaps(false);
        switchList.setOnClickListener(v -> {
            dismissKeyboard();
            hidden = !hidden;
            order = savedOrder();
            render(true);
        });
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                clear.setVisibility(s.length() == 0 ? View.GONE : View.VISIBLE);
                render(true);
            }
        });
        render(true);
    }

    private TextView control(LinearLayout row, Runnable action) {
        TextView button = ui.label(row, "", 14, ui.accent, true);
        button.setMinimumHeight(ui.dp(46));
        button.setGravity(Gravity.CENTER_VERTICAL);
        button.setFocusable(true);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private void dismissKeyboard() {
        owner.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(), 0);
    }

    private String orderKey() { return hidden ? "prices.hiddenOrder" : "prices.reviewOrder"; }

    private Order savedOrder() {
        List<Order> choices = Order.choices(hidden);
        String saved = preferences.getString(orderKey(), "");
        for (Order choice : choices) if (choice.name().equals(saved)) return choice;
        return choices.get(0);
    }

    private void chooseOrder() {
        dismissKeyboard();
        List<Order> choices = Order.choices(hidden);
        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) labels[i] = choices.get(i).label;
        new AlertDialog.Builder(owner).setTitle("Сортировка")
                .setSingleChoiceItems(labels, choices.indexOf(order), (d, i) -> {
                    d.dismiss();
                    order = choices.get(i);
                    preferences.edit().putString(orderKey(), order.name()).apply();
                    render(true);
                }).setNegativeButton("Отмена", null).show();
    }

    private void choosePeriod() {
        dismissKeyboard();
        new AlertDialog.Builder(owner).setTitle("Период покупок")
                .setSingleChoiceItems(new String[]{"90 дней", "Всё время"}, all ? 1 : 0, (d, i) -> {
                    d.dismiss();
                    all = i == 1;
                    render(true);
                }).setNegativeButton("Отмена", null).show();
    }

    void refresh(PriceCatalogue data) {
        catalogue = data;
        render(false);
    }

    private void render(boolean reset) {
        int first = list.getFirstVisiblePosition();
        int top = list.getChildCount() == 0 ? 0 : list.getChildAt(0).getTop();
        String search = query.getText().toString().trim();
        items = catalogue.review(group, all, search, hidden, order);
        title.setText(owner.getString(hidden ? R.string.review_hidden_title : R.string.review_title, items.size()));
        period.setText(all ? "Всё время ▾" : "90 дней ▾");
        sort.setText(order.title);
        sort.setContentDescription("Сортировка · " + order.label);
        switchList.setText(hidden ? "К списку" : "Скрытые");
        if (!search.isEmpty()) empty.setText("Ничего не найдено. Попробуй другие слова или сбрось поиск.");
        else if (!all) empty.setText(hidden ? "За 90 дней скрытых товаров нет." : "За 90 дней нечего уточнять.");
        else empty.setText(hidden ? "Здесь появятся скрытые товары." : "В этом списке больше нет товаров.");
        adapter.notifyDataSetChanged();
        if (!items.isEmpty())
            list.setSelectionFromTop(reset ? 0 : Math.min(first, items.size() - 1), reset ? 0 : top);
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Item getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Row row = recycled == null ? new Row() : (Row) recycled.getTag();
            row.bind(getItem(position));
            return row.root;
        }
    }

    private final class Row {
        final LinearLayout root = ui.box(null, false);
        final LinearLayout card = ui.card(root, ui.surface);
        final TextView name, shop, price, reason, links;
        final ImageButton eye;
        Item item;

        Row() {
            root.setTag(this);
            ui.pad(card, 14, 10);
            LinearLayout header = ui.box(card, true);
            LinearLayout labels = ui.box(header, false);
            ui.expand(labels);
            name = ui.label(labels, "", 15, ui.ink, true);
            shop = ui.label(labels, "", 13, ui.muted, false);
            eye = ui.icon(header, R.drawable.ic_eye_off, "Скрыть", () -> {
                if (!saving.contains(item.key())) change.accept(item, !hidden);
            });
            price = ui.label(card, "", 14, ui.value, true);
            ui.gap(card, 5);
            LinearLayout bottom = ui.box(card, true);
            reason = ui.label(bottom, "", 14, ui.accent, true);
            ui.expand(reason);
            links = ui.label(bottom, "", 14, ui.accent, true);
            links.setMinimumHeight(ui.dp(48));
            links.setGravity(Gravity.CENTER_VERTICAL);
            links.setFocusable(true);
            links.setOnClickListener(v -> {
                dismissKeyboard();
                receipts.accept(item);
            });
            card.setFocusable(true);
            card.setOnClickListener(v -> {
                if (saving.contains(item.key())) return;
                dismissKeyboard();
                edit.accept(item);
            });
        }

        void bind(Item entry) {
            item = entry;
            name.setText(item.name());
            String date;
            if (hidden && order != Order.NEWEST_FIRST && order != Order.OLDEST_FIRST) {
                OffsetDateTime time = catalogue.hiddenAt(item);
                date = time == null ? "дата скрытия неизвестна" : "скрыт " + time.format(HIDDEN_TIME);
            } else {
                date = item.addedAt() == null ? PriceText.date(item.last().date())
                        : "добавлен " + PriceText.date(item.addedAt().toLocalDate());
            }
            shop.setText(owner.getString(R.string.review_shop_date,
                    item.shop().isEmpty() ? "Без магазина" : item.shop(), date));
            String line = "";
            if (item.sale() != null) line = item.sale().line();
            else if (item.last().packPrice() != null) line = Ui.money(item.last().packPrice().toPlainString()) + "/уп.";
            price.setText(line);
            price.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
            reason.setText(owner.getString(R.string.review_missing, item.missing()));
            int count = catalogue.links.count(item);
            links.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
            links.setText(owner.getString(R.string.product_receipts, count));
            boolean busy = saving.contains(item.key());
            eye.setEnabled(!busy);
            eye.setAlpha(busy ? 0.35f : 1f);
            eye.setImageResource(hidden ? R.drawable.ic_eye : R.drawable.ic_eye_off);
            String action = hidden ? "Вернуть в список для всей семьи" : "Скрыть у всей семьи";
            eye.setContentDescription(action + " · " + item.name());
            eye.setTooltipText(action);
        }
    }
}
