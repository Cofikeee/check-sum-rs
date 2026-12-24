package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** A draft holds only explicit changes. Opening a clean name doesn't overwrite the source spelling. */
final class PurchaseEditor {
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int DECIMAL = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
    private final Activity owner;
    private final Ui ui;
    private final FamilyApi api;
    private final Executor executor;
    private final List<Line> lines = new ArrayList<>();
    private LocalDate date;
    private EditText total;
    private TextView balance;
    private BigDecimal initialTotal;
    private boolean manual, refund;
    private JSONArray categories;
    private AlertDialog dialog;

    PurchaseEditor(Activity owner, Ui ui, FamilyApi api, Executor executor) {
        this.owner = owner;
        this.ui = ui;
        this.api = api;
        this.executor = executor;
    }

    void show(JSONObject row, Consumer<JSONObject> save) {
        manual = row.optBoolean("manual");
        refund = row.optBoolean("refund");
        date = LocalDate.parse(row.optString("purchased").substring(0, 10));
        initialTotal = money(row);
        ScrollView scroll = new ScrollView(owner);
        LinearLayout form = ui.box(scroll, false);
        ui.pad(form, 18, 10);
        String initialShop = row.isNull("shop") ? "" : row.optString("shop");
        EditText shop = field(form, "Магазин", initialShop, InputType.TYPE_CLASS_TEXT);
        ui.gap(form, 8);
        LinearLayout period = ui.box(form, true);
        ui.expand(ui.label(period, refund ? "Дата возврата" : "Дата покупки", 15, ui.muted, false));
        Button day = ui.button(period, date.format(FORMAT), false, () -> {});
        day.setOnClickListener(v -> {
            DatePickerDialog pick = new DatePickerDialog(owner, (p,y,m,d) -> {
                date = LocalDate.of(y, m + 1, d);
                day.setText(date.format(FORMAT));
            }, date.getYear(), date.getMonthValue() - 1, date.getDayOfMonth());
            pick.getDatePicker().setMaxDate(LocalDate.now(ZoneId.of("Europe/Belgrade"))
                    .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli());
            pick.show();
        });
        ui.gap(form, 14);
        ui.label(form, "Выбранная категория запомнится для одноимённых товаров.", 13, ui.muted, false);
        JSONArray items = row.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++)
            lines.add(new Line(form, items.optJSONObject(i), i + 1));
        if (!manual) {
            ui.gap(form, 12);
            total = field(form, refund ? "Сумма возврата в RSD без минуса" : "Итого в RSD", "", DECIMAL);
            total.setOnFocusChangeListener((v, focused) -> recalculate());
            watch(total);
            balance = ui.label(form, "", 14, ui.muted, false);
            recalculate();
        }
        dialog = new AlertDialog.Builder(owner).setTitle(refund ? "Изменить возврат" : "Изменить покупку").setView(scroll)
                .setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null).show();
        Button confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        confirm.setTextColor(ui.value);
        confirm.setOnClickListener(v -> {
            try {
                JSONObject patch = new JSONObject();
                String value = shop.getText().toString().trim();
                if (!value.equals(initialShop)) patch.put("shop", checkedText(shop));
                if (!row.optString("purchased").startsWith(date.toString())) patch.put("date", date.toString());
                JSONArray changes = new JSONArray();
                for (Line line : lines) {
                    JSONObject fields = line.patch();
                    if (fields != null) changes.put(fields);
                }
                if (changes.length() > 0) patch.put("items", changes);
                if (total != null) {
                    BigDecimal amount = valueOrComputed();
                    if (refund ? amount.signum() >= 0 : amount.signum() <= 0) throw new IllegalArgumentException("Проверь итог");
                    if (amount.compareTo(computed()) != 0) patch.put("amount", amount.toPlainString());
                }
                if (patch.length() == 0) { dialog.dismiss(); return; }
                patch.put("manual", manual).put("id", row.getLong("id"))
                        .put("version", row.getLong("version")).put("request_id", UUID.randomUUID().toString());
                dialog.dismiss();
                save.accept(patch);
            } catch (IllegalArgumentException e) {
                Toast.makeText(owner, e.getMessage(), Toast.LENGTH_LONG).show();
            } catch (JSONException e) {
                Toast.makeText(owner, "Обнови историю перед правкой", Toast.LENGTH_LONG).show();
            }
        });
        loadCategories();
    }

    private void loadCategories() {
        executor.execute(() -> {
            try {
                JSONObject data = new OfflineStore(owner, api).read("sync");
                if (data == null || !data.has("categories")) data = api.request("sync", null);
                JSONArray options = data.getJSONArray("categories");
                owner.runOnUiThread(() -> {
                    if (dialog.isShowing()) categories = options;
                });
            } catch (Exception ignored) {
                // Without the first sync, other fields are still editable.
            }
        });
    }

    private EditText field(LinearLayout box, String label, String value, int type) {
        ui.label(box, label, 13, ui.muted, false);
        EditText edit = ui.field(box, label, type);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(type == DECIMAL ? 15 : Math.max(180, value.length()))});
        edit.setText(value);
        edit.setSelectAllOnFocus(type == DECIMAL);
        return edit;
    }

    private static String checkedText(EditText edit) {
        String s = edit.getText().toString().trim();
        if (s.isEmpty() || s.length() > 180) {
            edit.requestFocus();
            throw new IllegalArgumentException("Введи название до 180 символов");
        }
        return s;
    }

    private void watch(EditText edit) {
        edit.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(android.text.Editable e) { recalculate(); }
        });
    }

    private static BigDecimal money(JSONObject row) {
        return row.isNull("amount") ? BigDecimal.ZERO : new BigDecimal(row.optString("amount"));
    }

    private static BigDecimal parse(EditText field) {
        String s = field.getText().toString().trim().replace(',', '.');
        if (!s.matches("[0-9]{1,12}([.][0-9]{1,2})?")) throw new IllegalArgumentException("Проверь сумму в RSD");
        return new BigDecimal(s);
    }

    private BigDecimal computed() {
        BigDecimal result = initialTotal;
        for (Line line : lines) result = result.add(line.amount().subtract(line.initial));
        return result;
    }

    private BigDecimal valueOrComputed() {
        return total.length() == 0 ? computed() : refund ? parse(total).negate() : parse(total);
    }

    private void recalculate() {
        if (balance == null) return;
        try {
            total.setHint(computed().abs().toPlainString());
            BigDecimal diff = valueOrComputed();
            for (Line line : lines) diff = diff.subtract(line.amount());
            balance.setText(diff.signum() == 0 ? "Итог совпадает с суммой позиций"
                    : "Разница с позициями будет учтена отдельно · " + Ui.money(diff.toPlainString()));
        } catch (IllegalArgumentException e) {
            balance.setText(e.getMessage());
        }
    }

    private final class Line {
        final JSONObject source;
        final BigDecimal initial;
        final EditText name, amount;
        final TextView category;
        String selected;

        Line(LinearLayout parent, JSONObject item, int number) {
            source = item;
            initial = money(source);
            LinearLayout line = ui.card(parent, ui.paper);
            ui.pad(line, 12, 12);
            name = field(line, manual ? "Товар или услуга" : "Товар " + number,
                    item.optString("name"), InputType.TYPE_CLASS_TEXT);
            amount = field(line, manual ? "Сумма в RSD" : "За всё количество в RSD",
                    (refund ? initial.abs() : initial).toPlainString(), DECIMAL);
            watch(amount);
            ui.label(line, "Категория", 13, ui.muted, false);
            category = ui.label(line, item.isNull("category_narrow") ? "Выбрать категорию"
                    : item.optString("category_narrow"), 15, ui.value, true);
            category.setGravity(Gravity.CENTER_VERTICAL);
            category.setMinimumHeight(ui.dp(48));
            category.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    owner.getDrawable(R.drawable.ic_next), null);
            category.getCompoundDrawablesRelative()[2].setTint(ui.value);
            category.setFocusable(true);
            category.setOnClickListener(v -> choose());
        }

        void choose() {
            if (categories == null) {
                loadCategories();
                Toast.makeText(owner, "Подожди загрузки категорий или проверь сеть", Toast.LENGTH_SHORT).show();
                return;
            }
            String[] labels = new String[categories.length()];
            int index = -1;
            for (int i = 0; i < labels.length; i++) {
                JSONObject option = categories.optJSONObject(i);
                labels[i] = option.optString("label");
                if (option.optString("id").equals(selected == null ? source.optString("category_id") : selected)) index = i;
            }
            new AlertDialog.Builder(owner).setTitle("Категория")
                    .setSingleChoiceItems(labels, index, (d, i) -> {
                        selected = categories.optJSONObject(i).optString("id");
                        category.setText(labels[i]);
                        d.dismiss();
                    }).setNegativeButton("Отмена", null).show();
        }

        BigDecimal amount() {
            if (amount.getText().toString().equals(initial.toPlainString())) return initial;
            return refund && initial.signum() <= 0 ? parse(amount).negate() : parse(amount);
        }

        JSONObject patch() throws JSONException {
            JSONObject result = new JSONObject();
            if (!name.getText().toString().trim().equals(source.optString("name")))
                result.put("name", checkedText(name));
            BigDecimal value = amount();
            if (manual && value.signum() == 0) throw new IllegalArgumentException("Проверь сумму покупки");
            if (value.compareTo(initial) != 0) result.put("amount", value.toPlainString());
            if (selected != null) result.put("category", selected);
            return result.length() == 0 ? null : result.put("id", source.getLong("id"));
        }
    }
}
