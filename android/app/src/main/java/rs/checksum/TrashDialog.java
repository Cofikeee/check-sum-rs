package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.Executor;

final class TrashDialog {
    private final Activity owner;
    private final Ui ui;
    private final FamilyApi api;
    private final Executor executor;
    private final Runnable refresh;
    private final AlertDialog dialog;
    private final LinearLayout panel;

    TrashDialog(Activity owner, Ui ui, FamilyApi api, Executor executor, Runnable refresh) {
        this.owner = owner;
        this.ui = ui;
        this.api = api;
        this.executor = executor;
        this.refresh = refresh;
        ScrollView scroll = new ScrollView(owner);
        panel = ui.box(scroll, false);
        ui.pad(panel, 16, 12);
        dialog = new AlertDialog.Builder(owner).setTitle("Корзина").setView(scroll)
                .setNegativeButton("Закрыть", null).create();
    }

    void show() {
        dialog.show();
        load(0);
    }

    private void load(long id) {
        panel.removeAllViews();
        ui.label(panel, id == 0 ? "Загружаю…" : "Восстанавливаю…", 16, ui.muted, false);
        dialog.setCancelable(id == 0);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(id == 0);
        executor.execute(() -> {
            try {
                if (id != 0) {
                    api.request("trash/restore", new JSONObject().put("id", id));
                    owner.runOnUiThread(() -> {
                        if (owner.isDestroyed() || owner.isFinishing()) return;
                        refresh.run();
                        Toast.makeText(owner, "Покупка восстановлена", Toast.LENGTH_SHORT).show();
                    });
                }
                JSONArray rows = api.request("trash", null).getJSONArray("entries");
                owner.runOnUiThread(() -> render(rows, null));
            } catch (Exception failure) {
                String message = failure instanceof FamilyApi.Failure ? failure.getMessage()
                        : "Не удалось обновить корзину. Проверь подключение.";
                owner.runOnUiThread(() -> render(null, message));
            }
        });
    }

    private void render(JSONArray rows, String error) {
        if (owner.isDestroyed() || !dialog.isShowing()) return;
        dialog.setCancelable(true);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
        panel.removeAllViews();
        if (rows == null) {
            ui.label(panel, error, 15, ui.ink, false);
            ui.button(panel, "Обновить", false, () -> load(0));
            return;
        }
        ui.label(panel, rows.length() == 0 ? "Корзина пуста. Удалённые покупки хранятся 30 дней."
                : "Покупки семьи хранятся 30 дней. Время указано по Белграду.", 14, ui.muted, false);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            LinearLayout card = ui.card(panel, ui.paper);
            String shop = row.isNull("shop") ? "Без магазина" : row.optString("shop");
            String amount = row.isNull("amount") ? "" : "RSD".equals(row.optString("currency"))
                    ? Ui.money(row.optString("amount")) : row.optString("amount") + " " + row.optString("currency");
            String summary = shop + " · " + amount + "\n" + PriceText.date(row.optString("date"));
            ui.label(card, summary, 16, ui.ink, true);
            ui.label(card, "Восстановить до " + row.optString("expires"), 13, ui.muted, false);
            ui.gap(card, 8);
            ui.brandButton(card, "Восстановить", true, () ->
                    new AlertDialog.Builder(owner).setTitle("Вернуть в общую историю?")
                            .setMessage(summary).setNegativeButton("Отмена", null)
                            .setPositiveButton("Восстановить", (d, which) -> load(row.optLong("id"))).show());
        }
    }
}
