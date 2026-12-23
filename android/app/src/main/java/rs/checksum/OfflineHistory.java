package rs.checksum;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Project the durable outbox onto a freshly read month. Never write a projected month to disk. */
final class OfflineHistory {
    static JSONObject project(YearMonth month, JSONObject base, JSONObject sync, JSONArray queue)
            throws JSONException {
        String key = month.toString();
        boolean unavailable = base == null && (sync == null || months(sync, "months").contains(month));
        if (base == null) base = new JSONObject().put("month", key).put("total", "0")
                .put("member", sync == null ? "" : sync.optString("member"))
                .put("entries", new JSONArray());
        if (queue.length() == 0) return unavailable ? null : base;
        JSONArray original = base.getJSONArray("entries");
        List<JSONObject> rows = new ArrayList<>();
        Set<String> known = new HashSet<>();
        for (int i = 0; i < original.length(); i++) {
            JSONObject row = original.getJSONObject(i);
            rows.add(row);
            if (!row.isNull("request_id")) known.add(row.getString("request_id"));
        }
        for (int index = 0; index < queue.length(); index++) {
            JSONObject action = queue.getJSONObject(index);
            if (action.has("error")) continue;
            JSONObject body = action.getJSONObject("body");
            String path = action.getString("path");
            String id = action.getString("id");
            String status = action.has("result") ? "Сохранено · обновляем историю" : "Ждёт отправки";
            JSONObject previous = action.optJSONObject("original");
            if (previous != null) {
                rows.removeIf(row -> same(row, previous));
                if (!path.equals("purchases/edit") || !key.equals(action.optString("month"))) continue;
                JSONObject edited = edit(previous, body, sync);
                rows.add(edited.put("offline_status", "Изменено · " + status).put("offline_id", id));
                continue;
            }
            if (path.equals("statement")) {
                JSONArray purchases = body.getJSONArray("purchases");
                for (int i = 0; i < purchases.length(); i++) {
                    JSONObject purchase = purchases.getJSONObject(i);
                    if (!purchase.getString("purchased").startsWith(key)
                            || !known.add(purchase.getString("request_id"))) continue;
                    rows.add(purchase(purchase, action, sync, base, "Выписка · " + status));
                }
                continue;
            }
            if (!action.getString("month").equals(key) || !known.add(id)) continue;
            JSONObject result = action.optJSONObject("result");
            if (result != null && rows.stream().anyMatch(row -> row.optLong("id") == result.optLong("id")
                    && row.optBoolean("manual") == path.equals("manual"))) continue;
            rows.add(purchase(body, action, sync, base, status));
        }
        if (unavailable && rows.isEmpty()) return null;
        rows.sort(Comparator.comparing((JSONObject row) -> row.optString("purchased")).reversed());
        BigDecimal total = BigDecimal.ZERO;
        for (JSONObject row : rows)
            if (!row.isNull("amount")) total = total.add(new BigDecimal(row.getString("amount")));
        return base.put("entries", new JSONArray(rows)).put("total", total.toPlainString())
                .put("incomplete", unavailable);
    }

    static Set<YearMonth> months(JSONObject source, String field) {
        Set<YearMonth> result = new HashSet<>();
        JSONArray values = source == null ? null : source.optJSONArray(field);
        for (int i = 0; values != null && i < values.length(); i++)
            result.add(YearMonth.parse(values.optString(i)));
        return result;
    }

    static boolean same(JSONObject first, JSONObject second) {
        return first.optLong("id") == second.optLong("id")
                && first.optBoolean("manual") == second.optBoolean("manual");
    }

    private static JSONObject purchase(JSONObject body, JSONObject action, JSONObject sync,
                                       JSONObject base, String status) throws JSONException {
        String id = action.getString("id");
        long local = UUID.fromString(body.optString("request_id", id)).getMostSignificantBits() | Long.MIN_VALUE;
        String path = action.getString("path");
        JSONObject row = new JSONObject().put("id", local).put("offline_id", id)
                .put("member", base.optString("member"))
                .put("payment", body.opt("payment")).put("number", body.opt("number"));
        // The purchase date of a queued QR scan is unknown until verification.
        if (!body.isNull("purchased")) {
            String purchased = body.getString("purchased");
            if (!body.isNull("clock")) purchased += "T" + body.getString("clock");
            row.put("purchased", purchased);
        }
        String shop = body.optString("merchant", "QR-чек");
        String currency = body.optString("currency", "RSD");
        JSONArray items = new JSONArray();
        if (path.equals("manual")) {
            String[] fields = body.getString("text").split("\\s*\\|\\s*", -1);
            shop = fields[0];
            row.put("manual", true);
            JSONObject item = new JSONObject().put("name", fields[1]).put("unit", fields[2])
                    .put("quantity", fields[3]).put("amount", body.getString("amount")).put("pending", true);
            price(item);
            items.put(item);
        } else if (path.equals("chat/purchases")) {
            items = new JSONArray(body.getJSONArray("items").toString());
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                if (!item.isNull("category")) category(item, item.getString("category"), sync);
                if (!currency.equals("RSD")) item.remove("amount");
                else price(item);
            }
        } else if (path.equals("statement") && currency.equals("RSD")) {
            items.put(new JSONObject().put("name", shop).put("amount", body.getString("amount")));
        }
        if (currency.equals("RSD")) row.put("amount", body.opt("amount"));
        else status += " · " + body.getString("amount") + " " + currency;
        return row.put("shop", shop).put("items", items).put("offline_status", status);
    }

    private static JSONObject edit(JSONObject previous, JSONObject body, JSONObject sync) throws JSONException {
        JSONObject row = new JSONObject(previous.toString());
        if (body.has("shop")) row.put("shop", body.getString("shop"));
        if (body.has("date")) row.put("purchased", body.getString("date")
                + previous.getString("purchased").substring(10));
        BigDecimal total = row.isNull("amount") ? BigDecimal.ZERO : new BigDecimal(row.getString("amount"));
        JSONArray items = row.getJSONArray("items");
        JSONArray changes = body.optJSONArray("items");
        for (int i = 0; changes != null && i < changes.length(); i++) {
            JSONObject change = changes.getJSONObject(i);
            for (int j = 0; j < items.length(); j++) {
                JSONObject item = items.getJSONObject(j);
                if (item.optLong("id", item.optLong("source_id")) != change.getLong("id")) continue;
                if (change.has("name")) item.put("name", change.getString("name"));
                if (change.has("category")) category(item, change.getString("category"), sync);
                if (change.has("amount")) {
                    String amount = change.getString("amount");
                    total = SyncPolicy.adjusted(total, item.isNull("amount") ? "" : item.getString("amount"), amount);
                    item.put("amount", amount);
                    price(item);
                }
            }
        }
        if (row.optBoolean("manual") && body.has("amount") && items.length() == 1) {
            JSONObject item = items.getJSONObject(0);
            item.put("amount", body.getString("amount"));
            price(item);
        }
        return row.put("amount", body.optString("amount", total.toPlainString()));
    }

    private static void category(JSONObject item, String id, JSONObject sync) throws JSONException {
        item.put("category_id", id);
        JSONArray categories = sync == null ? null : sync.optJSONArray("categories");
        for (int i = 0; categories != null && i < categories.length(); i++) {
            JSONObject category = categories.getJSONObject(i);
            if (!id.equals(category.optString("id"))) continue;
            item.put("category_wide", category.opt("category_wide"))
                    .put("category_narrow", category.opt("category_narrow")).put("pending", false);
            return;
        }
        item.remove("category_narrow");
        item.put("category_wide", id);
    }

    private static void price(JSONObject item) throws JSONException {
        try {
            BigDecimal quantity = new BigDecimal(item.optString("quantity_value", item.optString("quantity", "1")));
            item.put("price", new BigDecimal(item.getString("amount"))
                    .divide(quantity, 2, RoundingMode.HALF_UP).toPlainString());
        } catch (ArithmeticException | NumberFormatException invalid) {
            item.remove("price");
        }
    }
}
