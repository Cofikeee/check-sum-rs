package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.YearMonth;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/** The user can inspect a refused change before discarding it or editing the current server row. */
final class OfflineQueueDialog {
    private final Activity owner;
    private final OfflineStore store;
    private final Executor executor;
    private final BiConsumer<JSONObject, JSONObject> correct;
    private final Runnable refresh;

    OfflineQueueDialog(Activity owner, OfflineStore store, Executor executor,
                       BiConsumer<JSONObject, JSONObject> correct, Runnable refresh) {
        this.owner = owner;
        this.store = store;
        this.executor = executor;
        this.correct = correct;
        this.refresh = refresh;
    }

    void show(JSONArray queue) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(owner).setTitle("Очередь отправки")
                .setNegativeButton("Закрыть", null).setPositiveButton("Обновить", (d, i) -> refresh.run());
        if (queue.length() == 0) {
            dialog.setMessage("Нет отложенных изменений. История обновится автоматически при подключении.");
        } else {
            String[] names = new String[queue.length()];
            for (int i = 0; i < names.length; i++) {
                JSONObject action = queue.optJSONObject(i);
                names[i] = (action.has("error") ? "Проверь · " : "") + label(action);
            }
            dialog.setItems(names, (d, i) -> detail(queue, queue.optJSONObject(i)));
        }
        dialog.show();
    }

    private static String label(JSONObject action) {
        JSONObject body = action.optJSONObject("body");
        JSONObject original = action.optJSONObject("original");
        String name = switch (action.optString("path")) {
            case "manual" -> body.optString("text").split("\\|")[0].trim() + " · " + Ui.money(body.optString("amount"));
            case "chat/purchases" -> body.optString("merchant") + " · " + body.optString("amount")
                    + " " + body.optString("currency");
            case "scan" -> "QR-чек";
            case "statement" -> "Выписка · покупок " + body.optJSONArray("purchases").length();
            case "purchases/edit" -> "Правка · " + original.optString("shop");
            default -> "Удаление · " + original.optString("shop");
        };
        return name + " · " + action.optString("month");
    }

    private static String patch(JSONObject body) {
        StringBuilder lines = new StringBuilder();
        for (String key : new String[]{"shop", "date", "amount"})
            if (body.has(key)) lines.append("\n").append(body.optString(key)).append(key.equals("amount") ? " RSD" : "");
        JSONArray items = body.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            lines.append("\n• ").append(row.optString("name", "Позиция"));
            if (row.has("amount")) lines.append(" · ").append(row.optString("amount")).append(" RSD");
            if (row.has("category")) lines.append(" · ").append(row.optString("category"));
        }
        return lines.toString();
    }

    private void detail(JSONArray queue, JSONObject action) {
        String id = action.optString("id");
        String state = action.has("result") ? "Покупка на сервере. Осталось обновить историю."
                : action.optString("error", "Отправим автоматически при подключении.");
        if (action.optString("path").equals("purchases/edit"))
            state += "\n\nТвои изменения" + patch(action.optJSONObject("body"));
        AlertDialog.Builder dialog = new AlertDialog.Builder(owner).setTitle(label(action)).setMessage(state)
                .setNegativeButton("Назад", (d, i) -> show(queue));
        if (action.has("error") && action.has("original") && action.optInt("status") != 404)
            dialog.setPositiveButton("Сверить", (d, i) -> compare(action));
        else dialog.setPositiveButton("Повторить", (d, i) -> OfflineSync.resolve(store, id, true));
        if (!action.has("result")) dialog.setNeutralButton("Убрать", (d, i) ->
                new AlertDialog.Builder(owner).setTitle("Убрать из очереди?")
                        .setMessage("Изменения на телефоне пропадут. Если сервер уже принял запись, она останется в истории.")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Убрать", (a, b) -> OfflineSync.resolve(store, id, false)).show());
        dialog.show();
    }

    private void compare(JSONObject action) {
        JSONObject original = action.optJSONObject("original");
        executor.execute(() -> {
            try {
                Set<YearMonth> months = new LinkedHashSet<>();
                months.add(YearMonth.parse(original.getString("purchased").substring(0, 7)));
                months.addAll(OfflineHistory.months(store.read("sync"), "months"));
                for (YearMonth month : months) {
                    JSONObject history = store.read("month-" + month);
                    if (history == null) continue;
                    JSONObject latest = ReceiptView.find(history, original);
                    if (latest == null) continue;
                    if (action.optInt("status") == 409 && latest.optLong("version") == original.optLong("version"))
                        break;
                    owner.runOnUiThread(() -> {
                        if (store.active() && !owner.isDestroyed()) confirm(action, latest);
                    });
                    return;
                }
            } catch (Exception ignored) {
                // A deleted or moved purchase may not be present until the next refresh.
            }
            owner.runOnUiThread(() -> {
                if (owner.isDestroyed() || !store.active()) return;
                Toast.makeText(owner, "Запись не найдена. Обнови историю и проверь очередь", Toast.LENGTH_LONG).show();
                refresh.run();
            });
        });
    }

    private void confirm(JSONObject action, JSONObject latest) {
        boolean edit = action.optString("path").equals("purchases/edit");
        String message = latest.optString("shop") + " · " + Ui.money(latest.optString("amount"))
                + "\n" + latest.optString("purchased").substring(0, 10)
                + (edit ? "\n\nТвои изменения" + patch(action.optJSONObject("body"))
                + "\n\nВнеси нужные правки в обновлённую запись." : "\n\nУдалить эту версию для всей семьи?");
        new AlertDialog.Builder(owner).setTitle("Текущая версия").setMessage(message)
                .setNegativeButton("Отмена", null)
                .setPositiveButton(edit ? "Исправить" : "Удалить", (d, i) -> correct.accept(action, latest)).show();
    }
}
