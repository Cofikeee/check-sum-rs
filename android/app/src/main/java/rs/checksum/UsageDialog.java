package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Executor;

import static rs.checksum.Ui.RU;

final class UsageDialog {
    private final Activity owner;
    private final Ui ui;
    private final FamilyApi api;
    private final Executor executor;
    private final YearMonth current = YearMonth.now(ZoneId.of("Europe/Belgrade"));
    private YearMonth month = current;
    private AlertDialog dialog;
    private LinearLayout panel;
    private int generation;

    UsageDialog(Activity owner, Ui ui, FamilyApi api, Executor executor) {
        this.owner = owner;
        this.ui = ui;
        this.api = api;
        this.executor = executor;
    }

    static String usd(String amount) {
        BigDecimal value = new BigDecimal(amount);
        if (value.signum() > 0 && value.compareTo(new BigDecimal("0.00001")) < 0) return "< $0.00001";
        return "$" + value.setScale(5, RoundingMode.HALF_UP).toPlainString();
    }

    void show() {
        ScrollView scroll = new ScrollView(owner);
        panel = ui.box(scroll, false);
        ui.pad(panel, 20, 12);
        dialog = new AlertDialog.Builder(owner).setTitle("Расходы GPT").setView(scroll)
                .setPositiveButton("Закрыть", null).show();
        load(month);
    }

    private void load(YearMonth target) {
        month = target;
        int ticket = ++generation;
        panel.removeAllViews();
        LinearLayout bar = ui.box(panel, true);
        ui.monthArrow(bar, "‹", "Предыдущий месяц", () -> load(target.minusMonths(1)));
        var title = ui.label(bar, target.format(DateTimeFormatter.ofPattern("LLLL yyyy", RU)), 16, ui.ink, true);
        title.setGravity(android.view.Gravity.CENTER);
        ui.expand(title);
        Button next = ui.brandButton(bar, "›", true, () -> load(target.plusMonths(1)));
        next.setContentDescription("Следующий месяц");
        next.setEnabled(target.isBefore(current));
        next.setAlpha(next.isEnabled() ? 1f : .35f);
        var loading = ui.label(panel, "Загружаем расходы…", 15, ui.muted, false);
        executor.execute(() -> {
            JSONObject response;
            try {
                response = api.request("usage?month=" + target, null);
            } catch (Exception e) {
                response = null;
            }
            JSONObject data = response;
            owner.runOnUiThread(() -> {
                if (owner.isDestroyed() || !dialog.isShowing() || ticket != generation) return;
                panel.removeView(loading);
                if (data == null || !data.has("usd")) {
                    ui.button(panel, "Повторить загрузку", false, () -> load(target));
                    return;
                }
                render(data);
            });
        });
    }

    private void row(String label, String value) {
        ui.gap(panel, 9);
        LinearLayout line = ui.box(panel, true);
        ui.expand(ui.label(line, label, 15, ui.muted, false));
        ui.label(line, value, 15, ui.ink, true);
    }

    private void render(JSONObject data) {
        ui.gap(panel, 14);
        ui.label(panel, usd(data.optString("usd")), 28, ui.ink, true);
        ui.label(panel, "За месяц · вся семья · запросов " + data.optLong("calls"), 14, ui.muted, false);
        JSONArray groups = data.optJSONArray("groups");
        String[] names = {"Текст", "Фото", "Категории", "Справочник товаров"};
        String[] keys = {"text", "photo", "category", "catalogue"};
        for (int n = 0; n < keys.length; n++) {
            String cost = "0";
            for (int i = 0; i < groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                if (keys[n].equals(group.optString("purpose"))) cost = group.optString("usd");
            }
            row(names[n], usd(cost));
        }
        ui.gap(panel, 14);
        ui.label(panel, "Токены за месяц", 16, ui.ink, true);
        row("Входящие", String.format(RU, "%,d", data.optLong("input_tokens")));
        row("Из них из кеша", String.format(RU, "%,d", data.optLong("cached_tokens")));
        row("Исходящие", String.format(RU, "%,d", data.optLong("output_tokens")));
        JSONObject all = data.optJSONObject("lifetime");
        ui.gap(panel, 9);
        row("За всё время", usd(all.optString("usd")));
        ui.gap(panel, 10);
        String note = all.isNull("since") ? "Запросов пока нет." : "Учёт с " + all.optString("since") + ".";
        if (all.optInt("unpriced") > 0) note += " Без цены за всё время: " + all.optInt("unpriced") + ".";
        ui.label(panel, note + " Оценка по тарифам API без налогов. В бюджет семьи не входит.", 13, ui.muted, false);
    }
}
