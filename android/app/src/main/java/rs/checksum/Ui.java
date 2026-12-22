package rs.checksum;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.Locale;

final class Ui {
    static final int WHITE = 0xffffffff, GREEN = 0xff105449, MINT = 0xffccf4d7;
    final boolean dark;
    final int ink, muted, accent, paper, surface, primary, secondary, divider;
    final int value;
    static final Locale RU = new Locale("ru", "RU");
    private final Context context;

    static boolean isDark(Context context) {
        int mode = context.getSharedPreferences("appearance", Context.MODE_PRIVATE).getInt("theme", 0);
        int night = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == 2 || (mode == 0 && night == Configuration.UI_MODE_NIGHT_YES);
    }

    Ui(Context context) {
        this.context = context;
        dark = isDark(context);
        ink = dark ? 0xffe9e9ed : 0xff14352f;
        muted = dark ? 0xffafb0b8 : 0xff536e68;
        accent = dark ? context.getColor(R.color.dark_accent) : GREEN;
        paper = dark ? context.getColor(R.color.dark_background) : 0xfff1f5f2;
        surface = dark ? context.getColor(R.color.dark_surface) : WHITE;
        primary = dark ? 0xff425e89 : GREEN;
        secondary = dark ? 0xff2b2c31 : MINT;
        divider = dark ? 0xff38393e : 0xffdbe6e1;
        value = dark ? 0xffd9dbe2 : accent;
    }

    static int guideColor(Context context) {
        return isDark(context) ? 0xffdce7ff : MINT;
    }

    int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    void pad(View view, int x, int y) {
        view.setPadding(dp(x), dp(y), dp(x), dp(y));
    }

    void round(View view, int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(radius));
        shape.setColor(color);
        view.setBackground(shape);
    }

    LinearLayout box(ViewGroup parent, boolean horizontal) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (horizontal) layout.setGravity(Gravity.CENTER_VERTICAL);
        if (parent != null) parent.addView(layout);
        return layout;
    }

    LinearLayout card(LinearLayout parent, int color) {
        gap(parent, 10);
        LinearLayout card = box(parent, false);
        round(card, color, 20);
        pad(card, 18, 16);
        return card;
    }

    void gap(LinearLayout parent, int height) {
        parent.addView(new View(context), 1, dp(height));
    }

    static void restoreScroll(ScrollView viewport, int offset) {
        if (offset <= 0) return;
        // scrollTo clamps the offset to zero until the new content has been measured.
        viewport.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                 int oldL, int oldT, int oldR, int oldB) {
                v.removeOnLayoutChangeListener(this);
                viewport.scrollTo(0, offset);
            }
        });
    }

    void expand(View view) {
        view.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
    }

    TextView label(LinearLayout parent, String value, int size, int color, boolean bold) {
        TextView text = new TextView(context);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) text.setTypeface(Typeface.DEFAULT_BOLD);
        parent.addView(text);
        return text;
    }

    ImageButton icon(LinearLayout parent, int drawable, String description, Runnable action) {
        ImageButton button = new ImageButton(context);
        TypedValue ripple = new TypedValue();
        context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        button.setBackgroundResource(ripple.resourceId);
        button.setImageResource(drawable);
        button.setColorFilter(value);
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setOnClickListener(v -> action.run());
        parent.addView(button, dp(48), dp(48));
        return button;
    }

    Button button(LinearLayout parent, String title, boolean primary, Runnable run) {
        return button(parent, title, primary ? WHITE : value, primary ? this.primary : secondary, run);
    }

    Button brandButton(LinearLayout parent, String title, boolean primary, Runnable run) {
        return button(parent, title, primary ? WHITE : GREEN, primary ? GREEN : MINT, run);
    }

    private Button button(LinearLayout parent, String title, int textColor, int background, Runnable run) {
        Button button = new Button(context);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(dp(50));
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(textColor);
        round(button, background, 16);
        pad(button, 14, 10);
        button.setOnClickListener(v -> run.run());
        parent.addView(button);
        return button;
    }

    void monthArrow(LinearLayout parent, String arrow, String description, Runnable run) {
        Button button = brandButton(parent, arrow, true, run);
        button.setContentDescription(description);
        if (dark) {
            button.setStateListAnimator(null);
            button.setElevation(0);
        }
    }

    EditText field(LinearLayout parent, String hint, int type) {
        EditText edit = new EditText(context);
        edit.setInputType(type);
        edit.setSingleLine(true);
        edit.setTextSize(16);
        edit.setTextColor(ink);
        edit.setHintTextColor(muted);
        edit.setHint(hint);
        edit.setMinHeight(dp(54));
        parent.addView(edit);
        return edit;
    }

    static String money(String amount) {
        if (amount.isEmpty() || amount.equals("null")) return "—";
        NumberFormat format = NumberFormat.getNumberInstance(RU);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        return format.format(new BigDecimal(amount)) + " RSD";
    }

    static String category(String key) {
        return switch (key) {
            case "dairy" -> "Молочные продукты";
            case "bakery" -> "Выпечка";
            case "meat" -> "Мясо";
            case "vegetables" -> "Овощи";
            case "fruit" -> "Фрукты";
            case "prepared_food" -> "Готовая еда";
            case "beverages" -> "Напитки";
            case "snacks" -> "Снеки";
            case "personal_care" -> "Личная гигиена";
            case "household" -> "Для дома";
            case "adjustment" -> "Разница с итогом чека";
            default -> "Прочее";
        };
    }
}
