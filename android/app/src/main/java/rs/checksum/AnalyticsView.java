package rs.checksum;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import rs.checksum.AnalyticsBreakdown.Group;

import static rs.checksum.AnalyticsBreakdown.TOP;
import static rs.checksum.AnalyticsBreakdown.percentage;
import static rs.checksum.Ui.*;

/** Monthly overview and an expandable, text-equivalent legend for the ring. */
final class AnalyticsView {
    private static final int[] LIGHT = {
            0xff137765, 0xffd58a39, 0xffa04c67, 0xff8b9b50, 0xff956c4b, 0xff94a6a0
    };
    private static final int[] DARK = {
            0xff82c8af, 0xffdbab72, 0xffd88ba0, 0xffb0c27c, 0xffbd927b, 0xff929b97
    };
    private final Ui ui;
    private final int[] colors;
    private final Set<String> expanded = new HashSet<>();
    private String month;
    private boolean shops;
    private JSONObject source;
    private AnalyticsBreakdown data;

    AnalyticsView(Ui ui) {
        this.ui = ui;
        colors = ui.dark ? DARK : LIGHT;
    }

    void render(LinearLayout parent, JSONObject history, boolean showShops,
                java.util.function.Consumer<Boolean> switchTab) {
        shops = showShops;
        String current = history.optString("month");
        if (!current.equals(month)) expanded.clear();
        month = current;
        if (history != source) {
            data = aggregate(history);
            source = history;
        }
        LinearLayout card = ui.card(parent, ui.surface);
        LinearLayout tabs = ui.box(card, true);
        ui.round(tabs, ui.paper, 14);
        ui.pad(tabs, 3, 3);
        TextView groups = tab(tabs, "Категории");
        TextView stores = tab(tabs, "Магазины");
        LinearLayout content = ui.box(card, false);
        select(groups, !shops);
        select(stores, shops);
        overview(content, shops ? data.shops : data.categories);
        groups.setOnClickListener(v -> { if (shops) switchTab.accept(false); });
        stores.setOnClickListener(v -> { if (!shops) switchTab.accept(true); });
    }

    private static String text(JSONObject obj, String key, String fallback) {
        String s = obj.isNull(key) ? "" : obj.optString(key).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static BigDecimal amount(JSONObject obj, String key) {
        String value = text(obj, key, "");
        return value.isEmpty() ? null : new BigDecimal(value);
    }

    private static AnalyticsBreakdown aggregate(JSONObject history) {
        AnalyticsBreakdown data = new AnalyticsBreakdown();
        JSONArray rows = history.optJSONArray("entries");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String shop = text(row, "shop", "Без магазина");
            BigDecimal total = amount(row, "amount");
            BigDecimal itemSum = BigDecimal.ZERO;
            JSONArray items = row.optJSONArray("items");
            for (int j = 0; items != null && j < items.length(); j++) {
                JSONObject item = items.optJSONObject(j);
                if (item == null) continue;
                BigDecimal cost = amount(item, "amount");
                if (cost == null && items.length() == 1) cost = total;
                if (cost == null) continue;
                String fallback = item.optBoolean("pending") ? "В обработке" :
                        category(text(item, "category", "other"));
                String wide = text(item, "category_wide", text(item, "category_narrow", fallback));
                String narrow = text(item, "category_narrow", wide);
                data.addItem(shop, wide, narrow, text(item, "name", "Без названия"), cost);
                itemSum = itemSum.add(cost);
            }
            if (total != null) data.reconcile(shop, total, itemSum);
        }
        BigDecimal total = amount(history, "total");
        if (total != null) data.reconcile("Разница с итогом месяца", total, data.shops.amount);
        return data;
    }

    private TextView tab(LinearLayout tabs, String label) {
        TextView view = ui.label(tabs, label, 15, ui.ink, true);
        ui.expand(view);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(ui.dp(48));
        view.setFocusable(true);
        return view;
    }

    private void select(TextView view, boolean active) {
        ui.round(view, active ? ui.primary : ui.paper, 12);
        view.setTextColor(active ? Ui.WHITE : ui.muted);
        view.setSelected(active);
    }

    private void overview(LinearLayout box, Group root) {
        List<Group> rows = root.rows();
        BigDecimal positive = AnalyticsBreakdown.positiveTotal(rows);
        ui.gap(box, 18);
        if (positive.signum() > 0) {
            headline(box, rows, positive);
            ui.gap(box, 12);
            if (positive.compareTo(root.amount) != 0) {
                ui.label(box, "Доли показаны только для положительных сумм.", 13, ui.muted, false);
                ui.gap(box, 8);
            }
        } else {
            ui.label(box, rows.isEmpty() ? "Нет покупок с указанной суммой" :
                    "В этом месяце нет положительных сумм.", 15, ui.muted, false);
            ui.gap(box, 8);
        }
        String path = shops ? "shops" : "groups";
        int count = 0;
        while (count < rows.size() && rows.get(count).amount.signum() > 0) count++;
        int shown = Math.min(count, TOP);
        for (int i = 0; i < shown; i++) row(box, rows.get(i), path, 0, i, positive);
        if (count > shown) {
            List<Group> tail = rows.subList(shown, count);
            Group rest = new Group("Остальные (" + tail.size() + ")");
            rest.amount = AnalyticsBreakdown.positiveTotal(tail);
            expandable(ui.box(box, false), rest, path + "/more", 0, colors[TOP],
                    percentage(rest.amount, positive), details -> {
                        for (Group item : tail) row(details, item, path, 0, TOP, positive);
                    });
        }
        // A negative line must not lower the amount next to a positive slice.
        for (int i = count; i < rows.size(); i++) row(box, rows.get(i), path, 0, TOP, positive);
    }

    private void headline(LinearLayout parent, List<Group> rows, BigDecimal total) {
        Group largest = rows.get(0);
        String share = percentage(largest.amount, total);
        boolean compact = compact(parent);
        LinearLayout summary = ui.box(parent, !compact);
        summary.setGravity(Gravity.CENTER);
        FrameLayout graphic = new FrameLayout(parent.getContext());
        int size = ui.dp(compact ? 104 : 116);
        summary.addView(graphic, size, size);
        graphic.addView(new Ring(parent.getContext(), rows, total));
        TextView center = new TextView(parent.getContext());
        center.setGravity(Gravity.CENTER);
        center.setText(share);
        center.setTextColor(ui.value);
        center.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        center.setMaxLines(1);
        center.setAutoSizeTextTypeUniformWithConfiguration(12, 23, 1, TypedValue.COMPLEX_UNIT_SP);
        graphic.addView(center, new FrameLayout.LayoutParams(size * 2 / 3, -1, Gravity.CENTER));
        graphic.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);

        LinearLayout callout = ui.box(summary, false);
        if (compact) {
            callout.setGravity(Gravity.CENTER_HORIZONTAL);
            ui.gap(callout, 8);
        } else {
            ui.expand(callout);
            callout.setPadding(ui.dp(16), 0, 0, 0);
        }
        ui.label(callout, "Больше всего", 13, ui.muted, false);
        ui.gap(callout, 3);
        ui.label(callout, largest.name, 17, ui.ink, true);
        ui.gap(callout, 3);
        ui.label(callout, money(largest.amount.toPlainString()), 15, ui.value, true);
    }

    private boolean compact(View view) {
        var config = view.getResources().getConfiguration();
        return config.screenWidthDp < 350 || config.fontScale > 1.15f;
    }

    private void row(LinearLayout parent, Group group, String path, int depth, int index, BigDecimal total) {
        String key = path + "/" + group.name.length() + ":" + group.name;
        LinearLayout wrapper = ui.box(parent, false);
        if (depth > 0) wrapper.setPadding(ui.dp(12), 0, 0, 0);
        int color = group.amount.signum() > 0 ? colors[index] : ui.muted;
        String share = depth == 0 ? percentage(group.amount, total) : "";
        expandable(wrapper, group, key, depth, color, share, group.hasDetails() ? detail -> {
            for (Group child : group.details().rows()) row(detail, child, key, depth + 1, index, total);
        } : null);
    }

    private void expandable(LinearLayout parent, Group group, String key, int depth,
                            int color, String share, java.util.function.Consumer<LinearLayout> fill) {
        parent.addView(divider(parent.getContext()), -1, 1);
        LinearLayout line = ui.box(parent, true);
        ui.pad(line, 0, 9);
        line.setMinimumHeight(ui.dp(fill == null ? 40 : 54));
        if (depth == 0) {
            View dot = new View(parent.getContext());
            ui.round(dot, color, 5);
            line.addView(dot, ui.dp(10), ui.dp(10));
            line.addView(new View(parent.getContext()), ui.dp(10), 1);
        }
        String value = money(group.amount.toPlainString());
        boolean stacked = compact(parent) || value.length() > 14;
        LinearLayout labels = ui.box(line, false);
        ui.expand(labels);
        labels.setPadding(0, 0, ui.dp(6), 0);
        ui.label(labels, group.name, depth == 0 ? 15 : 14, ui.ink, depth == 0);
        if (stacked) {
            ui.label(labels, value + (share.isEmpty() ? "" : "  ·  " + share), 14, ui.value, true);
        } else {
            if (!share.isEmpty()) ui.label(labels, share, 13, ui.muted, false);
            ui.label(line, value, depth == 0 ? 15 : 14, ui.value, depth == 0);
        }
        if (fill == null) return;

        TextView arrow = ui.label(line, "", 20, ui.muted, false);
        arrow.setGravity(Gravity.END);
        arrow.setMinWidth(ui.dp(22));
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout detail = ui.box(parent, false);
        Runnable update = () -> {
            boolean open = expanded.contains(key);
            arrow.setText(open ? "−" : "+");
            line.setContentDescription(group.name + ", " + value + (share.isEmpty() ? "" : ", " + share)
                    + (open ? ", свернуть" : ", раскрыть"));
            detail.removeAllViews();
            if (open) fill.accept(detail);
        };
        line.setFocusable(true);
        line.setOnClickListener(v -> {
            if (!expanded.add(key)) expanded.remove(key);
            update.run();
        });
        update.run();
    }

    private View divider(Context context) {
        View v = new View(context);
        v.setBackgroundColor(ui.divider);
        return v;
    }

    private final class Ring extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private final List<Float> angles = new ArrayList<>();

        Ring(Context context, List<Group> rows, BigDecimal total) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            for (int i = 0; i < rows.size() && i <= TOP; i++) {
                BigDecimal value = i == TOP ? AnalyticsBreakdown.positiveTotal(rows.subList(i, rows.size()))
                        : rows.get(i).amount;
                if (value.signum() <= 0) break;
                angles.add(value.divide(total, MathContext.DECIMAL64).floatValue() * 360);
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            float width = getWidth() * 0.125f;
            paint.setStrokeWidth(width);
            float inset = width / 2 + 1;
            bounds.set(inset, inset, getWidth() - inset, getHeight() - inset);
            float start = -90;
            for (int i = 0; i < angles.size(); i++) {
                float sweep = angles.get(i);
                float gap = angles.size() == 1 ? 0 : Math.min(sweep / 4, 2);
                paint.setColor(colors[i]);
                canvas.drawArc(bounds, start + gap / 2, sweep - gap, false, paint);
                start += sweep;
            }
        }
    }
}
