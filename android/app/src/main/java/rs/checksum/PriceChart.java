package rs.checksum;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.TypedValue;
import android.view.View;

import java.util.List;

import rs.checksum.PriceCatalogue.Point;

/** The chronological, text-equivalent list below the chart also includes the shop and package. */
@SuppressLint("ViewConstructor") // Constructed only with a selected product, never inflated from XML.
final class PriceChart extends View {
    private final Ui ui;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path line = new Path();
    private final long[] days;
    private final double[] prices;
    private final String first, last, low, high;
    private final double min, max;

    PriceChart(Context context, Ui ui, List<Point> history, boolean pack) {
        super(context);
        this.ui = ui;
        days = new long[history.size()];
        prices = new double[days.length];
        int bottom = 0, top = 0;
        for (int i = 0; i < days.length; i++) {
            Point row = history.get(i);
            days[i] = row.date().toEpochDay();
            prices[i] = row.amount(pack).doubleValue();
            if (prices[i] < prices[bottom]) bottom = i;
            if (prices[i] > prices[top]) top = i;
        }
        min = prices[bottom];
        max = prices[top];
        low = history.get(bottom).amount(pack).toPlainString().replace('.', ',');
        high = history.get(top).amount(pack).toPlainString().replace('.', ',');
        first = PriceText.date(history.get(0).date());
        last = PriceText.date(history.get(days.length - 1).date());
        paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11,
                getResources().getDisplayMetrics()));
        paint.setStrokeJoin(Paint.Join.ROUND);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override protected void onDraw(Canvas canvas) {
        float label = Math.max(paint.measureText(low), paint.measureText(high));
        float right = getWidth() - ui.dp(6);
        boolean axis = label < right * .42f;
        float left = axis ? label + ui.dp(10) : ui.dp(6);
        float top = paint.getTextSize(), bottom = getHeight() - 2 * top - ui.dp(4);
        if (right <= left || bottom <= top) return;
        paint.setColor(ui.muted);
        paint.setStyle(Paint.Style.FILL);
        if (axis) {
            float baseline = -(paint.ascent() + paint.descent()) / 2;
            if (min == max) canvas.drawText(low, 0, (top + bottom) / 2 + baseline, paint);
            else {
                canvas.drawText(high, 0, top + baseline, paint);
                canvas.drawText(low, 0, bottom + baseline, paint);
            }
        }
        float y = getHeight() - paint.descent();
        if (first.equals(last)) {
            canvas.drawText(first, (left + right - paint.measureText(first)) / 2, y, paint);
        } else if (paint.measureText(first) + paint.measureText(last) < getWidth() - ui.dp(6)) {
            canvas.drawText(first, 0, y, paint);
            canvas.drawText(last, getWidth() - paint.measureText(last), y, paint);
        }
        paint.setColor(ui.divider);
        paint.setStrokeWidth(ui.dp(1));
        for (int i = 0; i < 3; i++) {
            float level = top + (bottom - top) * i / 2;
            canvas.drawLine(left, level, right, level, paint);
        }
        long span = days[days.length - 1] - days[0];
        line.rewind();
        paint.setColor(ui.accent);
        for (int i = 0; i < days.length; i++) {
            float x = span == 0 ? (left + right) / 2 : left + (right - left) * (days[i] - days[0]) / span;
            y = min == max ? (top + bottom) / 2 : top + (bottom - top) * (float) ((max - prices[i]) / (max - min));
            if (i == 0) line.moveTo(x, y);
            else line.lineTo(x, y);
            if (i == days.length - 1 || i == 0 || days.length < 32) {
                canvas.drawCircle(x, y, ui.dp(i == days.length - 1 ? 4 : 3), paint);
            }
        }
        paint.setStrokeWidth(ui.dp(2));
        paint.setStyle(Paint.Style.STROKE);
        canvas.drawPath(line, paint);
    }
}
