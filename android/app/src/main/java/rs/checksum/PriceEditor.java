package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.text.method.DigitsKeyListener;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

import rs.checksum.PriceCatalogue.Item;

/** Only changed fields become manual overrides. Measured quantities belong to the receipt. */
final class PriceEditor {
    private static final String[] UNITS = {"", "kg", "l", "pcs", "g", "ml"};
    private static final String[] LABELS = {"Выбрать", "кг", "л", "шт.", "г", "мл"};
    private final Activity owner;
    private final Ui ui;
    private final FamilyApi api;
    private final Executor executor;
    private AlertDialog dialog;
    private LinearLayout form;
    private EditText kind, brand, variant, group, size;
    private Spinner unit;
    private CheckBox byWeight;

    PriceEditor(Activity owner, Ui ui, FamilyApi api, Executor executor) {
        this.owner = owner;
        this.ui = ui;
        this.api = api;
        this.executor = executor;
    }

    void show(Item item, PriceCatalogue catalogue, Runnable refresh) {
        ScrollView scroll = new ScrollView(owner);
        form = ui.box(scroll, false);
        ui.pad(form, 18, 10);
        ui.label(form, item.name(), 16, ui.ink, true);
        ui.label(form, (item.shop().isEmpty() ? "Без магазина" : item.shop()) + " · "
                + PriceText.date(item.last().date()), 14, ui.muted, false);
        ui.gap(form, 8);
        if (item.sale() != null) {
            PriceCatalogue.Sale sale = item.sale();
            if (!sale.category().isEmpty()) ui.label(form, sale.category(), 14, ui.muted, false);
            ui.label(form, sale.line(), 16, ui.value, true);
            if (sale.unit().isEmpty() && !item.weightOption())
                ui.label(form, "Единица покупки не указана", 13, ui.muted, false);
            if (!item.comparison().isEmpty()) ui.label(form, item.comparison(), 14, ui.muted, false);
            ui.gap(form, 6);
        }
        ui.label(form, "Правки действуют для всей семьи. Чеки останутся прежними.", 13, ui.muted, false);
        ui.gap(form, 14);
        kind = field("Вид товара", "Например, молоко", item.kind(), catalogue.kinds);
        brand = field("Бренд", "Необязательно", item.brand(), null);
        variant = field("Вариант", "Например, 2,8 %", item.variant(), null);
        if (item.weightOption()) {
            byWeight = new CheckBox(owner);
            byWeight.setText("Считать количество весом в кг");
            byWeight.setTextColor(ui.ink);
            byWeight.setMinHeight(ui.dp(48));
            byWeight.setChecked(item.measured());
            form.addView(byWeight);
            ui.label(form, "Касса указала дробное количество без единицы. Сними отметку, если товар продавался поштучно.",
                    13, ui.muted, false);
            ui.gap(form, 12);
        } else if (item.measured()) {
            ui.label(form, "Количество уже указано в чеке", 14, ui.muted, false);
            ui.gap(form, 14);
        } else {
            ui.label(form, "Сколько в одной упаковке", 13, ui.muted, false);
            LinearLayout line = ui.box(form, true);
            int decimal = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
            size = ui.field(line, "Количество", decimal);
            size.setKeyListener(DigitsKeyListener.getInstance("0123456789.,"));
            size.setRawInputType(decimal);
            size.setSelectAllOnFocus(true);
            boolean small = (item.unit().equals("kg") || item.unit().equals("l"))
                    && item.size() != null && item.size().compareTo(BigDecimal.ONE) < 0;
            if (item.size() != null) {
                BigDecimal initial = small ? item.size().movePointRight(3) : item.size();
                size.setText(initial.stripTrailingZeros().toPlainString().replace('.', ','));
            }
            ui.expand(size);
            unit = new Spinner(owner, Spinner.MODE_DROPDOWN);
            ArrayAdapter<String> adapter = new ArrayAdapter<>(owner, android.R.layout.simple_spinner_item, LABELS);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            unit.setAdapter(adapter);
            String initialUnit = small ? (item.unit().equals("kg") ? "g" : "ml") : item.unit();
            for (int i = 0; i < UNITS.length; i++) if (UNITS[i].equals(initialUnit)) unit.setSelection(i);
            unit.setContentDescription("Единица измерения");
            line.addView(unit, -2, ui.dp(54));
            ui.label(form, "Например, 150 г, 968 мл или 3 шт.", 13, ui.muted, false);
            ui.gap(form, 12);
        }
        group = field("Группа сравнения", "По виду товара", item.group(), catalogue.groups);
        ui.label(form, "Введи название новой группы или оставь поле пустым для сравнения по виду. "
                        + "Литры, килограммы и штуки считаются отдельно.",
                13, ui.muted, false);
        TextView reset = ui.label(form, "Сбросить группу и сравнивать по виду", 14, ui.accent, true);
        reset.setGravity(Gravity.CENTER_VERTICAL);
        reset.setMinimumHeight(ui.dp(48));
        reset.setFocusable(true);
        reset.setOnClickListener(v -> group.setText(""));

        dialog = new AlertDialog.Builder(owner).setTitle(item.comparable() ? "Изменить товар" : "Уточнить товар")
                .setView(scroll).setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                boolean pack = !item.measured() && !item.weightOption();
                String selected = pack ? UNITS[unit.getSelectedItemPosition()] : "";
                Map<String, String> changes = changes(item, value(kind), value(brand), value(variant), value(group),
                        selected, pack ? value(size) : "");
                if (item.weightOption() && byWeight.isChecked() != item.measured()) {
                    changes.put("size", byWeight.isChecked() ? "1" : "");
                }
                if (changes.isEmpty()) {
                    dialog.dismiss();
                    return;
                }
                save(body(item, changes), refresh);
            } catch (IllegalArgumentException e) {
                Toast.makeText(owner, e.getMessage(), Toast.LENGTH_LONG).show();
            } catch (JSONException e) {
                Toast.makeText(owner, "Обнови цены перед правкой", Toast.LENGTH_LONG).show();
            }
        });
    }

    private EditText field(String label, String hint, String value, Set<String> options) {
        ui.label(form, label, 13, ui.muted, false);
        LinearLayout row = ui.box(form, true);
        EditText field = ui.field(row, hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ui.expand(field);
        field.setText(value);
        if (options != null && !options.isEmpty()) {
            TextView pick = ui.label(row, "Выбрать", 14, ui.accent, true);
            pick.setContentDescription("Выбрать из списка · " + label);
            pick.setGravity(Gravity.CENTER);
            pick.setMinimumHeight(ui.dp(48));
            pick.setFocusable(true);
            pick.setOnClickListener(v -> {
                String[] labels = options.toArray(new String[0]);
                new AlertDialog.Builder(owner).setTitle(label).setItems(labels, (d, i) -> {
                    field.setText(labels[i]);
                    field.setSelection(field.length());
                }).setNegativeButton("Отмена", null).show();
            });
        }
        return field;
    }

    private static String value(EditText field) {
        return field.getText().toString().trim();
    }

    static Map<String, String> changes(Item item, String kind, String brand, String variant, String group,
                                       String unit, String size) {
        Map<String, String> result = new HashMap<>();
        for (String text : new String[]{kind, brand, variant, group}) {
            if (text.codePointCount(0, text.length()) > 80)
                throw new IllegalArgumentException("В каждом названии должно быть до 80 символов");
        }
        if (!kind.equals(item.kind())) result.put("kind", kind);
        if (!brand.equals(item.brand())) result.put("brand", brand);
        if (!variant.equals(item.variant())) result.put("variant", variant);
        if (!group.equals(item.group())) result.put("group", group);
        if (!item.measured() && !item.weightOption()) {
            boolean small = unit.equals("g") || unit.equals("ml");
            if (small) unit = unit.equals("g") ? "kg" : "l";
            if (!unit.isEmpty() && !PriceCatalogue.validUnit(unit)) throw new IllegalArgumentException("Выбери единицу");
            if (!unit.equals(item.unit())) result.put("unit", unit);
            if (size.isEmpty()) {
                if (item.size() != null || result.containsKey("unit")) result.put("size", "");
            } else {
                String numeric = size.replace(',', '.');
                if (!numeric.matches("[0-9]{1,6}([.][0-9]{1,6})?"))
                    throw new IllegalArgumentException("Укажи количество с точностью до 6 знаков после запятой");
                BigDecimal amount = new BigDecimal(numeric).stripTrailingZeros();
                if (small) {
                    amount = amount.movePointLeft(3).stripTrailingZeros();
                    if (amount.scale() > 6) throw new IllegalArgumentException("Для граммов и миллилитров укажи до 3 знаков после запятой");
                }
                if (amount.signum() <= 0 || amount.compareTo(BigDecimal.valueOf(100000)) > 0)
                    throw new IllegalArgumentException("Количество должно быть больше 0 и не больше 100 000");
                if (unit.equals("pcs") && amount.scale() > 0)
                    throw new IllegalArgumentException("Укажи целое число штук");
                if (result.containsKey("unit") || item.size() == null || amount.compareTo(item.size()) != 0)
                    result.put("size", amount.toPlainString());
                if (unit.isEmpty() && (result.containsKey("unit") || result.containsKey("size")))
                    throw new IllegalArgumentException("Выбери единицу измерения");
            }
        }
        return result;
    }

    static JSONObject body(Item item, Map<String, String> changes) throws JSONException {
        JSONObject edit = new JSONObject().put("key", item.key()).put("version", item.version());
        for (var entry : changes.entrySet())
            edit.put(entry.getKey(), entry.getValue().isEmpty() ? JSONObject.NULL : entry.getValue());
        return new JSONObject().put("edits", new JSONArray().put(edit));
    }

    private void save(JSONObject body, Runnable refresh) {
        busy(true);
        executor.execute(() -> {
            int status = 0;
            String error = null;
            boolean changed = false;
            try {
                if (!api.active(BankListener.prefs(owner))) throw new FamilyApi.Failure("Подключение изменилось");
                changed = api.request("prices/catalogue", body).getInt("updated") > 0;
            } catch (FamilyApi.Failure failure) {
                status = failure.status;
                if (status == 401 || status == 403) error = "Нет доступа к справочнику семьи. Проверь подключение.";
                else if (status >= 500) error = "Сервер не смог сохранить правку. Попробуй позже.";
                else error = failure.getMessage();
            } catch (Exception failure) {
                error = "Не удалось подтвердить сохранение. Проверь сеть и попробуй ещё раз.";
            }
            boolean conflict = status == 409;
            String message = error;
            String success = changed ? "Справочник семьи обновлён" : "Данные не изменились";
            owner.runOnUiThread(() -> {
                if (owner.isFinishing() || owner.isDestroyed() || !dialog.isShowing()) return;
                busy(false);
                if (conflict) {
                    new AlertDialog.Builder(owner).setTitle("Товар уже изменился")
                            .setMessage("Правка не сохранена. Обнови цены и проверь данные перед повторной правкой.")
                            .setPositiveButton("Обновить", (d, i) -> {
                                dialog.dismiss();
                                refresh.run();
                            }).setNegativeButton("Назад", null).show();
                } else if (message != null) {
                    new AlertDialog.Builder(owner).setTitle("Не удалось сохранить")
                            .setMessage(message).setPositiveButton("Понятно", null).show();
                } else {
                    dialog.dismiss();
                    Toast.makeText(owner, success, Toast.LENGTH_SHORT).show();
                    refresh.run();
                }
            });
        });
    }

    private void busy(boolean saving) {
        dialog.setCancelable(!saving);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!saving);
        Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setEnabled(!saving);
        submit.setText(saving ? "Сохраняем…" : "Сохранить");
        enable(form, !saving);
    }

    private void enable(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) enable(group.getChildAt(i), enabled);
        }
    }
}
