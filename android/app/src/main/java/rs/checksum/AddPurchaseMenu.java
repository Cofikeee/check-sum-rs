package rs.checksum;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

/** The three ways to add a purchase without scanning a QR code. */
final class AddPurchaseMenu {
    private final Ui ui;
    private final Dialog dialog;
    private final LinearLayout sheet;

    static void show(Activity owner, Ui ui, Runnable chat, Runnable manual, Runnable statement) {
        new AddPurchaseMenu(owner, ui, chat, manual, statement);
    }

    private AddPurchaseMenu(Activity owner, Ui ui, Runnable chat, Runnable manual, Runnable statement) {
        this.ui = ui;
        dialog = new Dialog(owner);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window window = dialog.getWindow();
        window.setGravity(Gravity.BOTTOM);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setWindowAnimations(android.R.style.Animation_Dialog);
        ScrollView scroll = new ScrollView(owner);
        sheet = ui.box(scroll, false);
        float r = ui.dp(26);
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        background.setColor(ui.surface);
        scroll.setBackground(background);
        scroll.setClipToOutline(true);
        ui.pad(sheet, 20, 12);
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (v, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, 0, bars.right, bars.bottom);
            return insets;
        });
        View handle = new View(owner);
        ui.round(handle, ui.muted, 3);
        handle.setAlpha(.45f);
        var params = new LinearLayout.LayoutParams(ui.dp(40), ui.dp(4));
        params.gravity = Gravity.CENTER_HORIZONTAL;
        sheet.addView(handle, params);
        ui.gap(sheet, 16);
        ui.label(sheet, "Добавить покупку", 23, ui.ink, true);
        ui.gap(sheet, 10);
        option(R.drawable.ic_gpt, Ui.GREEN, Ui.MINT, "Чат с GPT", "Фото, голос или текст", chat);
        divider();
        option(R.drawable.ic_pen, ui.ink, ui.dark ? ui.secondary : 0xffe2ebe6,
                "Ввести вручную", "Магазин, товары и сумма", manual);
        divider();
        option(R.drawable.ic_freedom, Ui.WHITE, 0xff43b447,
                "Freedom Bank", "Импорт выписки PDF", statement);
        ui.gap(sheet, 10);
        ui.button(sheet, "Отмена", false, dialog::dismiss);
        ui.gap(sheet, 4);
        dialog.setContentView(scroll);
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
        window.setLayout(-1, -2);
    }

    private void divider() {
        View line = new View(sheet.getContext());
        line.setBackgroundColor(ui.divider);
        sheet.addView(line, -1, Math.max(1, ui.dp(1)));
    }

    private void option(int icon, int tint, int background, String title, String detail, Runnable action) {
        LinearLayout row = ui.box(sheet, true);
        ui.pad(row, 0, 14);
        row.setFocusable(true);
        row.setBackgroundResource(android.R.drawable.list_selector_background);
        ImageView mark = new ImageView(row.getContext());
        mark.setImageResource(icon);
        mark.setScaleType(ImageView.ScaleType.FIT_CENTER);
        mark.setColorFilter(tint);
        ui.round(mark, background, 14);
        ui.pad(mark, icon == R.drawable.ic_pen ? 10 : 7, icon == R.drawable.ic_pen ? 10 : 7);
        row.addView(mark, ui.dp(44), ui.dp(44));
        LinearLayout labels = ui.box(row, false);
        ui.expand(labels);
        ui.pad(labels, 12, 0);
        ui.label(labels, title, 17, ui.ink, true);
        ui.gap(labels, 2);
        ui.label(labels, detail, 14, ui.muted, false);
        ImageView arrow = new ImageView(row.getContext());
        arrow.setImageResource(R.drawable.ic_next);
        arrow.setColorFilter(ui.muted);
        row.addView(arrow, ui.dp(22), ui.dp(22));
        row.setOnClickListener(v -> {
            dialog.dismiss();
            action.run();
        });
    }
}
