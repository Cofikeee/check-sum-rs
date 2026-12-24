package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.concurrent.Executor;

/** Similarity is only a suggestion. Destructive choices require a second confirmation. */
final class DuplicateReview {
    private final Activity owner;
    private final Ui ui;
    private final FamilyApi api;
    private final Executor executor;
    private AlertDialog dialog;
    private LinearLayout panel;
    private Runnable refresh;
    private boolean changed;

    DuplicateReview(Activity owner, Ui ui, FamilyApi api, Executor executor) {
        this.owner = owner;
        this.ui = ui;
        this.api = api;
        this.executor = executor;
    }

    void show(Runnable refresh) {
        this.refresh = refresh;
        ScrollView scroll = new ScrollView(owner);
        panel = ui.box(scroll, false);
        ui.pad(panel, 18, 12);
        dialog = new AlertDialog.Builder(owner).setTitle("Проверить дубли").setView(scroll)
                .setNegativeButton("Закрыть", null).show();
        dialog.setOnDismissListener(d -> {
            if (changed && !owner.isFinishing() && !owner.isDestroyed()) refresh.run();
        });
        load(null);
    }

    private void load(JSONObject decision) {
        panel.removeAllViews();
        ui.label(panel, decision == null ? "Сравниваю покупки…" : "Сохраняю решение…", 16, ui.muted, false);
        dialog.setCancelable(decision == null);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(decision == null);
        executor.execute(() -> {
            JSONArray rows = null;
            boolean saved = false;
            String message = "Проверь подключение. Для сравнения нужна актуальная история.";
            try {
                if (decision != null) {
                    api.request("duplicates/resolve", decision);
                    saved = true;
                }
                rows = api.request("duplicates", null).getJSONArray("pairs");
            } catch (FamilyApi.Failure e) {
                message = e.getMessage();
            } catch (Exception ignored) { }
            String error = message;
            JSONArray data = rows;
            boolean applied = saved;
            owner.runOnUiThread(() -> {
                if (owner.isDestroyed() || !dialog.isShowing()) return;
                changed |= applied;
                dialog.setCancelable(true);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                panel.removeAllViews();
                panel.getParent().requestLayout();
                ((ScrollView) panel.getParent()).scrollTo(0, 0);
                if (data == null) {
                    ui.label(panel, error, 16, ui.muted, false);
                    ui.gap(panel, 8);
                    ui.button(panel, "Обновить", false, () -> load(null));
                } else if (data.length() == 0) {
                    ui.label(panel, "Похожих покупок нет", 17, ui.ink, true);
                } else {
                    ui.label(panel, "На проверке · " + data.length() + " пар. Выбери, какие записи оставить.",
                            14, ui.muted, false);
                    for (int i = 0; i < data.length(); i++) pair(data.optJSONObject(i));
                }
            });
        });
    }

    private String summary(JSONObject item) {
        String day = LocalDate.parse(item.optString("date")).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"));
        return (item.isNull("shop") ? "Без магазина" : item.optString("shop")) + " · "
                + Ui.money(item.optString("amount")) + "\n" + day
                + (item.isNull("clock") ? "" : "  " + item.optString("clock")) + " · " + item.optString("source")
                + (item.isNull("number") ? "" : "\n№ " + item.optString("number"));
    }

    private void pair(JSONObject pair) {
        ui.gap(panel, 20);
        ui.label(panel, pair.optString("reason"), 16, ui.ink, true);
        choice(pair, "left", "right");
        choice(pair, "right", "left");
        ui.gap(panel, 8);
        ui.button(panel, "Это разные покупки", false, () -> decide(pair, "both"));
    }

    private void choice(JSONObject pair, String keep, String remove) {
        JSONObject item = pair.optJSONObject(keep);
        LinearLayout box = ui.card(panel, ui.paper);
        ui.label(box, summary(item), 15, ui.ink, true);
        JSONArray lines = item.optJSONArray("items");
        for (int n = 0; n < lines.length(); n++) {
            JSONObject line = lines.optJSONObject(n);
            ui.gap(box, 4);
            ui.label(box, line.optString("name") + " · " + Ui.money(line.optString("amount")), 14, ui.muted, false);
        }
        ui.gap(box, 8);
        ui.brandButton(box, "Оставить эту покупку", true, () ->
                new AlertDialog.Builder(owner).setTitle("Удалить вторую запись?")
                        .setMessage("Останется\n" + summary(item) + "\n\nИз общей истории удалится\n"
                                + summary(pair.optJSONObject(remove)) + "\n\nДубль можно вернуть из корзины в течение 30 дней.")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Удалить дубль", (d, i) -> decide(pair, keep)).show());
    }

    private void decide(JSONObject pair, String keep) {
        HashMap<String, String> fields = new HashMap<>();
        fields.put("pair", pair.optString("pair"));
        fields.put("keep", keep);
        load(new JSONObject(fields));
    }
}
