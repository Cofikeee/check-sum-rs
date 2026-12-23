package rs.checksum;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.lifecycle.ViewModelProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

public final class ChatActivity extends ComponentActivity {
    private Ui ui;
    private FamilyApi api;
    private ChatSession session;
    private ScrollView scroll;
    private LinearLayout conversation, controls, attachment;
    private EditText editor;
    private ImageButton camera, microphone;

    private final ActivityResultLauncher<Intent> dictation = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                var phrases = result.getData().getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (phrases == null || phrases.isEmpty()) return;
                if (editor.length() > 0) editor.append(" ");
                editor.append(phrases.get(0));
                session.input = editor.getText().toString();
            });

    private void dictate() {
        if (!session.pending.isEmpty()) return;
        try {
            dictation.launch(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, "Опиши покупку"));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(this, "Голосовой ввод на устройстве недоступен", Toast.LENGTH_LONG).show();
        }
    }

    private final ActivityResultLauncher<Intent> photo = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null) return;
                if (data.getData() != null) {
                    session.attach(getContentResolver(), data.getData(), null);
                } else if (data.hasExtra(ChatCameraActivity.CAPTURE)) {
                    File file = new File(getCacheDir(), data.getStringExtra(ChatCameraActivity.CAPTURE));
                    session.attach(getContentResolver(), Uri.fromFile(file), file);
                }
            });

    private void takePhoto() {
        if (!session.pending.isEmpty()) return;
        session.input = editor.getText().toString();
        photo.launch(new Intent(this, ChatCameraActivity.class));
    }

    @Override protected void onCreate(Bundle state) {
        setTheme(Ui.isDark(this) ? R.style.ReceiptsDark : R.style.ReceiptsLight);
        super.onCreate(state);
        try {
            api = FamilyApi.load(getSharedPreferences("family", MODE_PRIVATE));
        } catch (Exception ignored) { }
        if (api == null) { finish(); return; }
        session = new ViewModelProvider(this).get(ChatSession.class);
        ui = new Ui(this);
        LinearLayout root = ui.box(null, false);
        root.setBackgroundColor(ui.paper);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(root);
        var bars = WindowCompat.getInsetsController(getWindow(), root);
        bars.setAppearanceLightStatusBars(!ui.dark);
        bars.setAppearanceLightNavigationBars(!ui.dark);
        getWindow().setStatusBarColor(ui.paper);
        getWindow().setNavigationBarColor(ui.paper);
        LinearLayout header = ui.box(root, true);
        ui.pad(header, 6, 6);
        ui.icon(header, R.drawable.ic_back, "Назад", this::finish);
        ui.expand(ui.label(header, "Чат с GPT", 21, ui.ink, true));
        ui.icon(header, R.drawable.ic_refresh, "Заново", this::reset);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        conversation = ui.box(scroll, false);
        ui.pad(conversation, 16, 10);
        attachment = ui.box(root, true);
        controls = ui.box(root, true);
        var margins = new LinearLayout.LayoutParams(-1, -2);
        margins.setMargins(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(12));
        controls.setLayoutParams(margins);
        ui.pad(controls, 6, 6);
        ui.round(controls, ui.dark ? ui.secondary : ui.surface, 30);
        camera = ui.icon(controls, R.drawable.ic_camera, "Сфотографировать чек", this::takePhoto);
        editor = ui.field(controls, "Опиши покупку", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        editor.setBackground(null);
        editor.setMinHeight(ui.dp(48));
        ui.pad(editor, 10, 8);
        editor.setSingleLine(false);
        editor.setMaxLines(4);
        editor.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3000)});
        editor.setText(session.input);
        editor.setSelection(editor.length());
        ui.expand(editor);
        microphone = ui.icon(controls, R.drawable.ic_mic, "Продиктовать", this::dictate);
        ImageButton send = ui.icon(controls, R.drawable.ic_send, "Отправить", () -> {
            session.input = editor.getText().toString();
            if (session.input.trim().isEmpty() && session.photo == null) {
                Toast.makeText(this, "Напиши сообщение или добавь фото", Toast.LENGTH_SHORT).show();
                return;
            }
            if (session.photo != null && session.photo.qr != null) {
                chooseQr();
            } else session.send(api);
        });
        ui.round(send, Ui.GREEN, 24);
        send.setColorFilter(Ui.WHITE);
        session.open(new OfflineStore(this, api));
        session.changed.observe(this, ignored -> render());
    }

    @Override protected void onPause() {
        if (editor != null && editor.isEnabled()) session.input = editor.getText().toString();
        if (session != null) session.persist();
        super.onPause();
    }

    private void chooseQr() {
        session.input = editor.getText().toString();
        String message = "Можно сохранить чек по QR без отправки фото в GPT.";
        if (!session.input.trim().isEmpty() || session.draft != null)
            message += " При выборе QR текущий текст и черновик не войдут в покупку.";
        new AlertDialog.Builder(this).setTitle("На фото есть QR чека").setMessage(message)
                .setPositiveButton("По QR", (d, i) -> session.saveQr())
                .setNeutralButton("Через GPT", (d, i) -> session.send(api))
                .setNegativeButton("Отмена", null).show();
    }

    private void reset() {
        if (!session.pending.isEmpty()) return;
        session.input = session.error = session.context = "";
        session.turns.clear();
        session.photoId = null;
        session.photo = null;
        session.draft = null;
        session.warning = null;
        session.persist();
        editor.setText("");
        render();
    }

    private void render() {
        if (session.saved != null) {
            setResult(RESULT_OK, new Intent().putExtra("month", session.saved.optString("month"))
                    .putExtra("request_id", session.saved.optString("request_id"))
                    .putExtra("queued", session.saved.optBoolean("queued")));
            finish();
            return;
        }
        boolean busy = !session.pending.isEmpty();
        for (int i = 0; i < controls.getChildCount(); i++) controls.getChildAt(i).setEnabled(!busy);
        if (!busy && !editor.getText().toString().equals(session.input)) {
            editor.setText(session.input);
            editor.setSelection(editor.length());
        }
        attachment.removeAllViews();
        attachment.setVisibility(session.photo == null ? View.GONE : View.VISIBLE);
        if (session.photo != null) {
            ui.pad(attachment, 16, 6);
            ImageView image = new ImageView(this);
            image.setImageBitmap(session.photo.thumbnail);
            attachment.addView(image, ui.dp(58), ui.dp(68));
            ui.expand(ui.label(attachment, "  Фото чека", 15, ui.ink, true));
            ui.icon(attachment, R.drawable.ic_clear, "Убрать фото", () -> {
                if (busy) return;
                session.input = editor.getText().toString();
                session.photo = null;
                session.persist();
                render();
            });
        }
        conversation.removeAllViews();
        boolean hasQr = session.photo != null && session.photo.qr != null;
        boolean welcome = session.turns.isEmpty() && !busy && session.photo == null;
        conversation.setGravity(welcome ? Gravity.CENTER_VERTICAL : Gravity.TOP);
        camera.setVisibility(welcome ? View.GONE : View.VISIBLE);
        microphone.setVisibility(welcome ? View.GONE : View.VISIBLE);
        editor.setHint(session.turns.isEmpty() ? "Опиши покупку" : "Уточни детали");
        if (welcome) {
            var title = ui.label(conversation, "Добавь чек или опиши покупку", 19, ui.ink, true);
            title.setGravity(Gravity.CENTER);
            ui.gap(conversation, 26);
            action(R.drawable.ic_camera, "Сфотографировать чек", Ui.GREEN, Ui.WHITE, this::takePhoto);
            ui.gap(conversation, 12);
            action(R.drawable.ic_mic, "Продиктовать", Ui.MINT, Ui.GREEN, this::dictate);
            ui.gap(conversation, 20);
            var privacy = ui.label(conversation, "Сначала ищем QR на телефоне. Перед отправкой в GPT скрой данные карты.", 13, ui.muted, false);
            privacy.setGravity(Gravity.CENTER);
            ui.pad(privacy, 16, 0);
        }
        for (ChatSession.Turn turn : session.turns) {
            LinearLayout card = ui.card(conversation, turn.user() ? ui.secondary : ui.surface);
            ui.label(card, turn.user() ? "Ты" : "GPT" + (turn.cost().isEmpty() ? "" : "  ·  " + turn.cost()), 13, ui.muted, true);
            ui.gap(card, 5);
            ui.label(card, turn.text(), 16, ui.ink, false);
        }
        if (hasQr && !busy) {
            LinearLayout choice = ui.card(conversation, ui.surface);
            ui.label(choice, "QR чека распознан", 19, ui.ink, true);
            ui.gap(choice, 6);
            ui.label(choice, "Можно получить чек без затрат на GPT. На сервер уйдёт только ссылка из QR.", 15, ui.muted, false);
            ui.gap(choice, 12);
            ui.brandButton(choice, "Сохранить по QR", true, () -> {
                if (editor.getText().toString().trim().isEmpty() && session.draft == null) session.saveQr();
                else chooseQr();
            });
            ui.gap(choice, 8);
            ui.button(choice, "Разобрать фото через GPT", false, () -> {
                session.input = editor.getText().toString();
                session.send(api);
            });
        } else if (!busy && session.photo != null) {
            LinearLayout info = ui.card(conversation, ui.surface);
            ui.label(info, "Фото готово", 19, ui.ink, true);
            ui.gap(info, 6);
            ui.label(info, "QR не найден. Нажми стрелку, чтобы отправить фото в GPT. Проверь, что на снимке нет данных карты.", 15, ui.muted, false);
        }
        if (!session.error.isEmpty()) {
            ui.gap(conversation, 12);
            ui.label(conversation, session.error, 15, ui.ink, true);
        }
        if (busy) {
            ui.gap(conversation, 14);
            ui.label(conversation, session.pending, 16, ui.muted, true);
        } else if (session.draft != null && session.photo == null) {
            preview(session.draft);
        }
        scroll.post(() -> scroll.scrollTo(0, welcome && session.error.isEmpty() ? 0 : conversation.getHeight()));
    }

    private void action(int icon, String title, int background, int foreground, Runnable run) {
        LinearLayout tile = ui.box(conversation, false);
        tile.setGravity(Gravity.CENTER);
        tile.setMinimumHeight(ui.dp(144));
        ui.pad(tile, 12, 18);
        ui.round(tile, background, 24);
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), tile.getBackground(), null));
        tile.setFocusable(true);
        tile.setOnClickListener(v -> run.run());
        ImageView mark = new ImageView(this);
        mark.setImageResource(icon);
        mark.setScaleType(ImageView.ScaleType.FIT_CENTER);
        mark.setColorFilter(foreground);
        tile.addView(mark, ui.dp(54), ui.dp(54));
        ui.gap(tile, 10);
        ui.label(tile, title, 18, foreground, true).setGravity(Gravity.CENTER);
    }

    private void preview(JSONObject draft) {
        LinearLayout card = ui.card(conversation, ui.surface);
        String currency = draft.optString("currency");
        ui.label(card, draft.optString("merchant"), 20, ui.ink, true);
        String date = LocalDate.parse(draft.optString("purchased")).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"));
        if (!draft.isNull("clock")) date += "  ·  " + draft.optString("clock");
        if (!draft.isNull("payment")) date += draft.optString("payment").equals("cash") ? "  ·  Наличные" : "  ·  Карта";
        ui.label(card, date, 14, ui.muted, false);
        if (!draft.isNull("number")) ui.label(card, "№ " + draft.optString("number"), 13, ui.muted, false);
        JSONArray items = draft.optJSONArray("items");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            ui.gap(card, 12);
            LinearLayout row = ui.box(card, true);
            ui.expand(ui.label(row, item.optString("name"), 15, ui.ink, false));
            ui.label(row, "  " + item.optString("amount") + " " + currency, 15, ui.ink, true);
            ui.label(card, item.optString("quantity") + " " + item.optString("unit").replace("pcs", "шт."), 13, ui.muted, false);
        }
        ui.gap(card, 16);
        ui.label(card, "Итого  " + draft.optString("amount") + " " + currency, 19, ui.ink, true);
        ui.gap(card, 12);
        if (session.warning != null) {
            ui.label(card, session.warning, 15, ui.dark ? 0xffffc785 : 0xff914d11, true);
            ui.gap(card, 10);
        }
        ui.brandButton(card, "Сохранить покупку", true, () -> {
            if (!editor.getText().toString().trim().isEmpty() || session.photo != null) {
                Toast.makeText(this, "Сначала отправь уточнение или очисти поле", Toast.LENGTH_LONG).show();
                return;
            }
            if (session.warning == null) session.save();
            else new AlertDialog.Builder(this).setTitle("Проверить дубликат")
                    .setMessage(session.warning + "\n\nЭто отдельная покупка?")
                    .setPositiveButton("Да, сохранить", (d, i) -> session.save())
                    .setNegativeButton("Отмена", null).show();
        });
    }
}
