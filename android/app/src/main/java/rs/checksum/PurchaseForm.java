package rs.checksum;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.AlertDialog;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

import static rs.checksum.Ui.*;

final class PurchaseForm {
    private static final String[] UNITS = {"pcs", "kg", "g", "l", "ml", "pack", "set"};
    private static final String[] LABELS = {"Штуки", "Килограммы", "Граммы", "Литры", "Миллилитры", "Упаковки", "Наборы"};
    private LocalDate purchased = LocalDate.now(OfflineStore.ZONE);
    private final Activity owner;
    private final Ui ui;
    private final Map<String, Map<String, String>> catalog = new LinkedHashMap<>();
    private final AutoCompleteTextView shop, product;
    private final Spinner unit;
    private final AlertDialog dialog;
    private final Map<String, String> products = new LinkedHashMap<>();

    PurchaseForm(Activity owner, Ui ui, JSONObject history, String merchant, String sum,
                 String title, Consumer<Map<String, String>> save) {
        this.owner = owner;
        this.ui = ui;
        ScrollView scroll = new ScrollView(owner);
        LinearLayout body = ui.box(scroll, false);
        ui.pad(body, 20, 10);
        LinearLayout dateRow = ui.box(body, true);
        ui.expand(ui.label(dateRow, "Дата покупки", 15, ui.muted, false));
        DateTimeFormatter format = DateTimeFormatter.ofPattern("dd.MM.yyyy");
        var day = ui.button(dateRow, purchased.format(format), false, () -> {});
        day.setOnClickListener(v -> {
            var dialog = new DatePickerDialog(owner, (picker, year, month, date) -> {
                purchased = LocalDate.of(year, month + 1, date);
                day.setText(purchased.format(format));
            }, purchased.getYear(), purchased.getMonthValue() - 1, purchased.getDayOfMonth());
            dialog.getDatePicker().setMaxDate(LocalDate.now(OfflineStore.ZONE)
                    .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli());
            dialog.show();
        });
        ui.gap(body, 8);
        shop = choice(body, "Магазин");
        shop.setText(merchant, false);
        product = choice(body, "Товар или услуга");
        int numeric = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
        LinearLayout fields = ui.box(body, true);
        LinearLayout left = ui.box(fields, false);
        ui.expand(left);
        ui.label(left, "Количество", 13, ui.muted, false);
        EditText qty = ui.field(left, "Количество", numeric);
        qty.setText(String.valueOf(1));
        LinearLayout right = ui.box(fields, false);
        ui.expand(right);
        ui.label(right, "Единица", 13, ui.muted, false);
        unit = new Spinner(owner, Spinner.MODE_DROPDOWN);
        ArrayAdapter<String> units = new ArrayAdapter<>(owner, android.R.layout.simple_spinner_item, LABELS);
        units.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        unit.setAdapter(units);
        right.addView(unit, -1, ui.dp(54));
        ui.label(body, "Сумма в RSD", 13, ui.muted, false);
        EditText amount = ui.field(body, "0,00", numeric);
        amount.setText(sum);
        dialog = new AlertDialog.Builder(owner).setTitle(title).setView(scroll)
                .setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String store = shop.getText().toString().trim();
            String name = product.getText().toString().trim();
            String total = amount.getText().toString().replace(',', '.');
            String count = qty.getText().toString().replace(',', '.');
            String text = String.join(" | ", store, name, UNITS[unit.getSelectedItemPosition()], count);
            if (store.isEmpty() || name.isEmpty() || store.contains("|") || name.contains("|")
                    || text.length() > 500 || !total.matches("[0-9]{1,12}([.][0-9]{1,2})?")
                    || new BigDecimal(total).signum() <= 0 || !count.matches("[0-9]+([.][0-9]+)?")
                    || new BigDecimal(count).signum() <= 0 || new BigDecimal(count).compareTo(BigDecimal.valueOf(1000000)) > 0) {
                Toast.makeText(owner, "Проверь магазин, товар, количество и сумму", Toast.LENGTH_LONG).show();
                return;
            }
            Map<String, String> fieldsToSave = new LinkedHashMap<>();
            fieldsToSave.put("text", text);
            fieldsToSave.put("purchased", purchased.toString());
            fieldsToSave.put("amount", total);
            dialog.dismiss();
            save.accept(fieldsToSave);
        });
        JSONArray entries = history.optJSONArray("entries");
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject row = entries.optJSONObject(i);
            JSONArray items = row.optJSONArray("items");
            for (int k = 0; items != null && k < items.length(); k++)
                remember(row.optString("shop", ""), items.optJSONObject(k));
        }
        updateCatalog(null);
        shop.setOnItemClickListener((p, v, pos, id) -> updateProducts());
        product.setOnItemClickListener((p, v, pos, id) -> {
            int index = Arrays.asList(UNITS).indexOf(products.get(product.getText().toString()));
            if (index >= 0) unit.setSelection(index);
        });
    }

    private void remember(String store, JSONObject item) {
        if (store.isEmpty() || store.contains("|") || item == null) return;
        String name = item.optString("name", "");
        if (name.isEmpty() || name.contains("|")) return;
        catalog.computeIfAbsent(store, k -> new LinkedHashMap<>()).putIfAbsent(name, item.optString("unit"));
    }

    void updateCatalog(JSONArray items) {
        if (!dialog.isShowing()) return;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null) remember(item.optString("shop", ""), item);
        }
        shop.setAdapter(new ArrayAdapter<>(owner, android.R.layout.simple_dropdown_item_1line,
                new ArrayList<>(catalog.keySet())));
        updateProducts();
    }

    private void updateProducts() {
        products.clear();
        for (var entry : catalog.entrySet())
            if (entry.getKey().equalsIgnoreCase(shop.getText().toString().trim()))
                products.putAll(entry.getValue());
        for (var group : catalog.values()) group.forEach(products::putIfAbsent);
        product.setAdapter(new ArrayAdapter<>(owner, android.R.layout.simple_dropdown_item_1line,
                new ArrayList<>(products.keySet())));
    }

    private AutoCompleteTextView choice(LinearLayout body, String label) {
        ui.label(body, label, 13, ui.muted, false);
        LinearLayout row = ui.box(body, true);
        AutoCompleteTextView field = new AutoCompleteTextView(owner);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setHint("Выбери или введи");
        field.setTextSize(16);
        field.setTextColor(ui.ink);
        field.setMinHeight(ui.dp(54));
        field.setThreshold(1);
        row.addView(field);
        ui.expand(field);
        TextView arrow = ui.label(row, "▾", 21, ui.accent, true);
        arrow.setContentDescription("Выбрать из списка · " + label);
        arrow.setGravity(Gravity.CENTER);
        arrow.setMinimumWidth(ui.dp(48));
        arrow.setMinimumHeight(ui.dp(48));
        arrow.setFocusable(true);
        View.OnClickListener show = v -> {
            field.requestFocus();
            if (field == product) updateProducts();
            if (field.getAdapter().getCount() > 0) field.showDropDown();
        };
        arrow.setOnClickListener(show);
        field.setOnClickListener(show);
        return field;
    }
}
