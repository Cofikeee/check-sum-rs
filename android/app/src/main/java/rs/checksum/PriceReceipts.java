package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.YearMonth;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;

import rs.checksum.PriceCatalogue.Item;
import rs.checksum.PriceLinks.Line;
import rs.checksum.PriceLinks.Receipt;

/** One row per receipt. Resolve the full receipt only when it is opened. */
final class PriceReceipts {
    private final Activity owner;
    private final Ui ui;
    private final OfflineStore store;
    private final Executor executor;
    private final ReceiptView receipts;
    private final Item item;
    private final AlertDialog dialog;
    private final TextView status;
    private final Rows adapter = new Rows();
    private List<Receipt> rows = Collections.emptyList();
    private boolean loading;

    PriceReceipts(Activity owner, Ui ui, FamilyApi api, Executor executor, ReceiptView receipts, Item item) {
        this.owner = owner;
        this.ui = ui;
        this.store = new OfflineStore(owner, api);
        this.executor = executor;
        this.receipts = receipts;
        this.item = item;

        LinearLayout panel = ui.box(null, false);
        LinearLayout header = ui.box(panel, false);
        ui.pad(header, 18, 14);
        ui.label(header, item.name(), 17, ui.ink, true);
        String scope = item.size() == null || !PriceCatalogue.validUnit(item.unit())
                ? item.shop() + " · фасовка не уточнена" : "Все магазины";
        if (item.size() != null && !item.measured() && PriceCatalogue.validUnit(item.unit()))
            scope += " · " + PriceText.size(item.size(), item.unit());
        ui.label(header, scope + " · всё время", 13, ui.muted, false);
        status = ui.label(header, "", 13, ui.value, true);
        ListView list = new ListView(owner);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> open(rows.get(position)));
        panel.addView(list, new LinearLayout.LayoutParams(-1, -2));
        dialog = new AlertDialog.Builder(owner).setView(panel).setPositiveButton("Закрыть", null).show();
    }

    void refresh(PriceLinks links) {
        if (!dialog.isShowing()) return;
        rows = links.receipts(item);
        adapter.notifyDataSetChanged();
        status();
    }

    void close() { dialog.dismiss(); }

    private void status() {
        status.setText(loading ? "Открываем чек…" : rows.isEmpty() ? "Покупки изменились. Обнови цены."
                : "Чеки · " + rows.size() + "   /   Сумма за товар");
    }

    private void open(Receipt row) {
        if (loading) return;
        loading = true;
        status();
        executor.execute(() -> {
            try {
                JSONObject purchase = lookup(YearMonth.from(row.date()), row.line());
                finish(row, purchase, "Чек изменён или удалён. Обнови цены.");
            } catch (Exception e) {
                finish(row, null, "Чек недоступен. Проверь соединение и повтори.");
            }
        });
    }

    private void finish(Receipt row, JSONObject purchase, String message) {
        owner.runOnUiThread(() -> {
            if (owner.isDestroyed() || owner.isFinishing() || !dialog.isShowing() || !store.active()) return;
            loading = false;
            status();
            if (purchase == null || !rows.contains(row)) Toast.makeText(owner, message, Toast.LENGTH_LONG).show();
            else receipts.show(purchase, row.line().itemId());
        });
    }

    private JSONObject lookup(YearMonth month, Line line) throws Exception {
        JSONObject cached = store.read("month-" + month);
        JSONObject sync = store.read("sync");
        JSONArray queue = store.queue();
        JSONObject saved = find(month, cached, sync, queue, line);
        if (saved != null) return saved;
        // The offline sync may still be fetching older months. Leave cache writes to its single writer.
        JSONObject fresh = store.api.request("history?month=" + month, null);
        return find(month, fresh, sync, store.queue(), line);
    }

    static JSONObject find(YearMonth month, JSONObject data, JSONObject sync, JSONArray queue, Line line)
            throws Exception {
        if (data == null || !month.toString().equals(data.optString("month"))) return null;
        JSONObject projected = OfflineHistory.project(month, data, sync, queue);
        JSONObject row = ReceiptView.find(projected, line.manual(), line.receiptId());
        JSONArray items = row == null ? null : row.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++)
            if (items.getJSONObject(i).optLong("id") == line.itemId()) return row;
        return null;
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Receipt getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Row row = recycled == null ? new Row() : (Row) recycled.getTag();
            Receipt receipt = getItem(position);
            row.shop.setText(receipt.shop());
            String date = PriceText.date(receipt.date());
            row.date.setText(receipt.line().manual() ? owner.getString(R.string.receipt_manual, date) : date);
            row.amount.setText(Ui.money(receipt.total().toPlainString()));
            return row.root;
        }
    }

    private final class Row {
        final LinearLayout root = ui.box(null, true);
        final TextView shop, date, amount;

        Row() {
            ui.pad(root, 18, 12);
            root.setTag(this);
            LinearLayout labels = ui.box(root, false);
            ui.expand(labels);
            shop = ui.label(labels, "", 15, ui.ink, true);
            date = ui.label(labels, "", 13, ui.muted, false);
            amount = ui.label(root, "", 15, ui.value, true);
            ui.label(root, "  ›", 20, ui.accent, false);
        }
    }
}
