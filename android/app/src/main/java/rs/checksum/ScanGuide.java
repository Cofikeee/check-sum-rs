package rs.checksum;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** Four corners only, so the QR code remains visible even in low light. */
final class ScanGuide extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final int color;

    ScanGuide(Context context) {
        super(context);
        color = Ui.guideColor(context);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    @Override protected void onDraw(Canvas canvas) {
        float density = getResources().getDisplayMetrics().density;
        float half = Math.min(getWidth(), getHeight()) * 0.38f;
        float length = half * 0.18f;
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        for (int i = 0; i < 4; i++) {
            paint.setStrokeWidth(5 * density);
            paint.setColor(0x66000000);
            drawCorner(canvas, half, length);
            paint.setStrokeWidth(3 * density);
            paint.setColor(color);
            drawCorner(canvas, half, length);
            canvas.rotate(90);
        }
    }

    private void drawCorner(Canvas canvas, float half, float length) {
        canvas.drawLine(-half, -half, -half + length, -half, paint);
        canvas.drawLine(-half, -half, -half, -half + length, paint);
    }
}
