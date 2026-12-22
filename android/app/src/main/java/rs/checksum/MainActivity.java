package rs.checksum;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static rs.checksum.Ui.*;

public final class MainActivity extends ComponentActivity {
    // A slow automatic refresh must never block a scan or a user-initiated request.
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final ActivityResultLauncher<Intent> chat = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null || this.api == null) return;
                toast(result.getData().getBooleanExtra("duplicate", false)
                        ? "Покупка уже есть в истории" : "Покупка сохранена");
                afterPurchase(YearMonth.parse(result.getData().getStringExtra("month")), null);
            });
    private final ActivityResultLauncher<Intent> scanner = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                String url = result.getData().getStringExtra(ScannerActivity.RESULT_URL);
                if (url != null) submitScan(url);
            });
    private SharedPreferences prefs;
    private FamilyApi api;
    private MonthCache<JSONObject> cache;
    private BankSettings bankSettings;
    private final SharedPreferences.OnSharedPreferenceChangeListener bankUpdates = (p, key) -> {
        if (BankListener.REFRESH.equals(key)) {
            cache.invalidate();
            pollHistory();
        }
        if (BankListener.LAST.equals(key) || BankListener.STATUS.equals(key)) bankSettings.refresh();
    };
    private Ui ui;
    private LinearLayout root;
    private LinearLayout page;

    public static final class Months extends ViewModel {
        final MonthCache<JSONObject> cache = new MonthCache<>();
    }

    private final ExecutorService readers = Executors.newFixedThreadPool(2);
    private MonthPager pager;
    private String member;
    private boolean shops;
    private ReceiptView receipts;
    private boolean resumed;
    private long pollDelay = 4000;
    private final Runnable poll = this::pollHistory;
    private YearMonth month = YearMonth.now(ZoneId.of("Europe/Belgrade"));
    private JSONObject history;
    private boolean busy;
    private boolean summary;
    private int generation;

    @Override protected void onCreate(Bundle saved) {
        setTheme(Ui.isDark(this) ? R.style.ReceiptsDark : R.style.ReceiptsLight);
        super.onCreate(saved);
        cache = new ViewModelProvider(this).get(Months.class).cache;
        ui = new Ui(this);
        receipts = new ReceiptView(this, ui, this::deletePurchase);
        root = ui.box(null, false);
        root.setBackgroundColor(ui.paper);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(root);
        getWindow().setStatusBarColor(ui.paper);
        getWindow().setNavigationBarColor(ui.paper);
        var bars = WindowCompat.getInsetsController(getWindow(), root);
        bars.setAppearanceLightStatusBars(!ui.dark);
        bars.setAppearanceLightNavigationBars(!ui.dark);
        prefs = getSharedPreferences("family", MODE_PRIVATE);
        bankSettings = new BankSettings(this, ui);
        if (saved != null) {
            month = YearMonth.parse(saved.getString("month", month.toString()));
            summary = saved.getBoolean("summary");
            shops = saved.getBoolean("shops");
        }
        try {
            api = FamilyApi.load(prefs);
        } catch (Exception e) {
            toast("Введи ключ доступа заново");
        }
        if (api == null) {
            cache.clear();
            connect();
        } else if (cache.get(month) != null) {
            history = cache.get(month);
            home();
            preload();
        } else refresh(month, null);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("month", month.toString());
        state.putBoolean("summary", pager == null ? summary : pager.summary);
        state.putBoolean("shops", pager == null ? shops : pager.shops);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        prefs.registerOnSharedPreferenceChangeListener(bankUpdates);
        bankSettings.resumed();
        BankSync.schedule(this);
        if (pager != null && !cache.fresh(month, SystemClock.elapsedRealtime())) pollHistory();
        else schedulePoll();
    }

    @Override protected void onPause() {
        resumed = false;
        prefs.unregisterOnSharedPreferenceChangeListener(bankUpdates);
        root.removeCallbacks(poll);
        super.onPause();
    }

    @Override protected void onDestroy() {
        receipts.close();
        readers.shutdownNow();
        cache.cancelRequests();
        executor.shutdownNow();
        super.onDestroy();
    }

    private void reset() {
        root.removeAllViews();
        ScrollView scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        page = ui.box(scroll, false);
        ui.pad(page, 18, 18);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private void connect() {
        reset();
        ui.gap(page, 40);
        ui.label(page, "Наши чеки", 34, ui.ink, true);
        ui.label(page, "Общие расходы семьи", 17, ui.muted, false);
        ui.gap(page, 16);
        LinearLayout card = ui.card(page, ui.surface);
        ui.label(card, "Подключение к серверу", 19, ui.ink, true);
        EditText address = ui.field(card, "https://…", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText key = ui.field(card, "Личный ключ доступа",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        ui.gap(card, 14);
        ui.button(card, "Подключиться", true, () -> {
            if (busy) return;
            try {
                FamilyApi client = new FamilyApi(address.getText().toString(), key.getText().toString());
                request(client, "history?month=" + month, null, data -> {
                    try {
                        client.save(prefs);
                    } catch (Exception e) {
                        toast("Не удалось сохранить ключ на устройстве");
                        return;
                    }
                    api = client;
                    displayHistory(month, data);
                });
            } catch (IllegalArgumentException e) {
                toast("Введи HTTPS-адрес и ключ доступа");
            }
        });
    }

    private void disconnect() {
        generation++;
        busy = false;
        root.removeCallbacks(poll);
        receipts.close();
        pager = null;
        member = null;
        cache.clear();
        shops = false;
        BankSync.cancel(this);
        prefs.edit().clear().apply();
        history = null;
        api = null;
        summary = false;
        connect();
    }

    private void request(FamilyApi client, String path, JSONObject body, Consumer<JSONObject> done) {
        root.removeCallbacks(poll);
        int current = ++generation;
        busy = true;
        if (pager != null) pager.enable(false);
        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        spinner.setIndeterminate(true);
        root.addView(spinner, 0, new LinearLayout.LayoutParams(-1, ui.dp(6)));
        executor.execute(() -> {
            try {
                JSONObject response = client.request(path, body);
                if ((body == null && response.optJSONArray("entries") == null)
                        || (path.equals("statement") && !response.has("added"))
                        || (path.equals("purchases/delete") && !response.has("deleted")))
                    throw new FamilyApi.Failure("Проверь адрес сервера");
                runOnUiThread(() -> {
                    root.removeView(spinner);
                    if (isDestroyed() || current != generation) return;
                    busy = false;
                    if (pager != null) pager.enable(true);
                    done.accept(response);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    root.removeView(spinner);
                    if (isDestroyed() || current != generation) return;
                    busy = false;
                    if (pager != null) pager.enable(true);
                    if (path.equals("scan")) {
                        toast(e instanceof FamilyApi.Failure ? e.getMessage()
                                : "Не удалось проверить чек. Попробуй отсканировать ещё раз.");
                        if (pager == null) refresh(month, null);
                        else schedulePoll();
                        return;
                    }
                    AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                            .setTitle("Не удалось выполнить запрос")
                            .setMessage(e instanceof FamilyApi.Failure ? e.getMessage()
                                    : "Проверь интернет, адрес и доступность сервера.")
                            .setPositiveButton("Повторить", (d, i) -> request(client, path, body, done))
                            .setNegativeButton("Закрыть", null);
                    if (api != null) dialog.setNeutralButton("Выйти", (d, i) -> disconnect());
                    dialog.show();
                    schedulePoll();
                });
            }
        });
    }

    private void refresh(YearMonth target, JSONObject open) {
        if (pager == null) {
            reset();
            toolbar(page, () -> refresh(target, open));
            ui.gap(page, 10);
            ui.button(page, "Сменить сервер", false, this::disconnect);
        }
        request(api, "history?month=" + target, null, data -> {
            displayHistory(target, data);
            if (open != null) {
                JSONObject row = ReceiptView.find(data, open);
                if (row != null) receipts.show(row);
            }
        });
    }

    private void displayHistory(YearMonth target, JSONObject data) {
        month = target;
        history = data;
        cache.centerOn(month);
        cache.put(month, data, SystemClock.elapsedRealtime());
        pollDelay = 4000;
        if (pager == null) home();
        else {
            pager.navigate(month);
            pager.update(month, false);
        }
        receipts.update(data);
        schedulePoll();
        preload();
    }

    private void selected(YearMonth target) {
        if (target.equals(month) || busy) return;
        month = target;
        cache.centerOn(month);
        history = cache.get(month);
        pollDelay = 4000;
        schedulePoll();
        loadMonth(month, false);
        preload();
    }

    private void preload() {
        loadMonth(month.minusMonths(1), false);
        loadMonth(month.plusMonths(1), false);
    }

    private void schedulePoll() {
        root.removeCallbacks(poll);
        if (resumed && !busy && history != null && history.optBoolean("pending"))
            root.postDelayed(poll, pollDelay);
    }

    private void pollHistory() {
        if (!resumed || busy || pager == null || api == null) return;
        loadMonth(month, true);
    }

    // Reuse a pending preload if the user swipes to that page before it completes.
    private void loadMonth(YearMonth target, boolean force) {
        if (!force && cache.fresh(target, SystemClock.elapsedRealtime())) return;
        MonthCache.Ticket ticket = cache.begin(target);
        if (ticket == null) return;
        FamilyApi client = api;
        JSONObject previous = cache.get(target);
        ExecutorService worker = target.equals(month) ? executor : readers;
        worker.execute(() -> {
            if (ticket.cancelled) return;
            JSONObject data = null;
            try {
                JSONObject response = client.request("history?month=" + target, null);
                if (response.optJSONArray("entries") != null) data = response;
            } catch (Exception ignored) {
                // Background requests never replace usable data with an error screen.
            }
            if (ticket.cancelled) return;
            JSONObject result = data;
            boolean changed = result != null && (previous == null || !result.toString().equals(previous.toString()));
            runOnUiThread(() -> {
                if (isDestroyed() || client != api || !cache.finish(target, ticket)) return;
                boolean visible = target.equals(month);
                if (result != null) cache.put(target, changed ? result : previous, SystemClock.elapsedRealtime());
                if (changed || (visible && result == null && previous == null))
                    pager.update(target, result == null);
                if (!visible) return;
                history = cache.get(month);
                if (changed) receipts.update(result);
                pollDelay = changed ? 4000 : Math.min(60000, pollDelay * 2);
                schedulePoll();
            });
        });
    }

    private void deletePurchase(JSONObject row) {
        if (api == null || busy) return;
        Map<String, Object> key = new HashMap<>();
        key.put("id", row.optLong("id"));
        key.put("manual", row.optBoolean("manual"));
        receipts.close();
        request(api, "purchases/delete", new JSONObject(key), result -> {
            toast(result.optBoolean("deleted") ? "Запись удалена" : "Запись уже удалена");
            afterPurchase(month, null);
        });
    }

    private void afterPurchase(YearMonth target, JSONObject open) {
        cache.invalidate();
        if (pager != null) pager.showHistory();
        summary = false;
        refresh(target, open);
    }

    private void submitScan(String url) {
        if (api == null) return;
        summary = false;
        if (pager != null) pager.showHistory();
        request(api, "scan", new JSONObject(Collections.singletonMap("url", url)), result -> {
            YearMonth target;
            try {
                target = YearMonth.parse(result.optString("month"));
            } catch (java.time.format.DateTimeParseException invalid) {
                toast("Не удалось проверить статус чека. Обнови историю.");
                if (pager == null) refresh(month, null);
                else schedulePoll();
                return;
            }
            Toast.makeText(this, result.optBoolean("duplicate")
                    ? "Чек уже есть в истории" : "Чек сохранён", Toast.LENGTH_SHORT).show();
            cache.invalidate();
            // Keep the list interactive while fetching the updated month.
            if (pager == null) refresh(target, null);
            else if (target.equals(month)) loadMonth(target, true);
            else pager.navigate(target);
        });
    }

    private void submitManual(Map<String, String> fields) {
        if (api == null) return;
        request(api, "manual", new JSONObject(fields), result -> {
            toast(result.optBoolean("duplicate") ? "Уже есть в истории" : "Покупка сохранена");
            Map<String, Object> open = new HashMap<>();
            open.put("id", result.optLong("id"));
            open.put("manual", true);
            afterPurchase(YearMonth.parse(result.optString("month")), new JSONObject(open));
        });
    }

    private LinearLayout toolbar(LinearLayout parent, Runnable reload) {
        LinearLayout title = ui.box(parent, true);
        if (parent == root) title.setPadding(ui.dp(18), ui.dp(12), ui.dp(8), ui.dp(2));
        ui.expand(ui.label(title, "Наши чеки", 24, ui.ink, true));
        ui.icon(title, ui.dark ? R.drawable.ic_sun : R.drawable.ic_moon,
                ui.dark ? "Включить светлую тему" : "Включить тёмную тему",
                () -> { if (!busy) applyTheme(ui.dark ? 1 : 2); });
        ui.icon(title, R.drawable.ic_refresh, "Обновить", () -> { if (!busy) reload.run(); });
        return title;
    }

    private void home() {
        root.removeAllViews();
        member = history.optString("member");
        LinearLayout title = toolbar(root, () -> refresh(month, null));
        ui.icon(title, R.drawable.ic_more, "Настройки · " + member, this::settings);
        pager = new MonthPager(root, ui, receipts, cache, month, summary, shops,
                this::selected, this::chooseMonth, this::pollHistory);
        LinearLayout actions = ui.box(root, true);
        ui.pad(actions, 16, 12);
        ui.expand(ui.brandButton(actions, "Сканировать QR", true, () -> {
            if (!busy) scanner.launch(new Intent(this, ScannerActivity.class));
        }));
        actions.addView(new View(this), ui.dp(10), 1);
        ui.brandButton(actions, "Добавить", false, this::add);
    }

    private final ActivityResultLauncher<String[]> openStatement = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null || api == null) return;
                documentTask("Читаем выписку…", () -> StatementReader.read(this, uri), this::confirmStatement);
            });
    private final ActivityResultLauncher<String> saveBackup = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/octet-stream"), uri -> {
                if (uri == null || api == null) return;
                FamilyApi client = api;
                documentTask("Создаём полную копию базы…", () -> {
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                        if (out == null) throw new java.io.IOException();
                        client.backup(out);
                    } catch (Exception error) {
                        try { android.provider.DocumentsContract.deleteDocument(getContentResolver(), uri); }
                        catch (Exception ignored) { /* Some providers cannot remove incomplete files. */ }
                        throw error;
                    }
                    return null;
                }, ignored -> toast("Копия сохранена и проверена"));
            });

    private void documentTask(String message, java.util.concurrent.Callable<JSONObject> task,
                              Consumer<JSONObject> success) {
        busy = true;
        if (pager != null) pager.enable(false);
        root.removeCallbacks(poll);
        AlertDialog wait = new AlertDialog.Builder(this).setMessage(message).setCancelable(false).show();
        executor.execute(() -> {
            try {
                JSONObject value = task.call();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    wait.dismiss();
                    busy = false;
                    if (pager != null) pager.enable(true);
                    schedulePoll();
                    success.accept(value);
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    wait.dismiss();
                    busy = false;
                    if (pager != null) pager.enable(true);
                    schedulePoll();
                    toast(error instanceof FamilyApi.Failure ? error.getMessage() :
                            "Не удалось обработать файл. Проверь файл и доступ к нему");
                });
            }
        });
    }

    private void confirmStatement(JSONObject body) {
        JSONArray rows = body.optJSONArray("purchases");
        StringBuilder message = new StringBuilder("Покупок по карте: ").append(rows.length());
        for (int i = 0; i < Math.min(rows.length(), 5); i++) {
            JSONObject row = rows.optJSONObject(i);
            message.append("\n\n").append(row.optString("merchant")).append("\n")
                    .append(row.optString("purchased")).append("  ·  ")
                    .append(row.optString("amount")).append(" ").append(row.optString("currency"));
        }
        if (rows.length() > 5) message.append("\nИ ещё ").append(rows.length() - 5);
        message.append("\n\nДобавим покупки без совпадений с чеками. Суммы переведём в RSD по курсу на дату покупки.");
        new AlertDialog.Builder(this).setTitle("Выписка Freedom Bank").setMessage(message.toString())
                .setNegativeButton("Отмена", null).setPositiveButton("Импортировать", (d, i) ->
                    request(api, "statement", body, result -> {
                        toast("Добавлено: " + result.optInt("added") + " · Есть чек: "
                                + result.optInt("matched") + " · Повторы: " + result.optInt("duplicates"));
                        afterPurchase(YearMonth.parse(result.optString("month")), null);
                    })).show();
    }

    private void backup() {
        new AlertDialog.Builder(this).setTitle("Полная копия PostgreSQL")
                .setMessage("Файл содержит данные всей семьи и служебные таблицы. Он не зашифрован. Выбери защищённую папку на телефоне.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Выбрать папку", (d, i) ->
                    saveBackup.launch("nashi-cheki-" + java.time.LocalDate.now() + ".dump")).show();
    }

    private void settings() {
        if (busy) return;
        new AlertDialog.Builder(this).setTitle(member)
                .setItems(new String[]{"Тема", "Уведомления банка", "Расходы GPT", "Сохранить копию базы", "Подключение и выход"},
                        (d, i) -> {
                            if (i == 0) chooseTheme();
                            else if (i == 1) bankSettings.show();
                            else if (i == 2) new UsageDialog(this, ui, api, executor).show();
                            else if (i == 3) backup();
                            else new AlertDialog.Builder(this).setTitle("Подключение")
                                    .setMessage(api.server + (BankSync.pending(prefs) > 0
                                            ? "\nПри выходе неотправленные покупки будут удалены." : ""))
                                    .setPositiveButton("Выйти", (a, b) -> disconnect())
                                    .setNegativeButton("Назад", null).show();
                        }).setNegativeButton("Закрыть", null).show();
    }

    private void applyTheme(int mode) {
        getSharedPreferences("appearance", MODE_PRIVATE).edit().putInt("theme", mode).apply();
        if (ui.dark != Ui.isDark(this)) recreate();
    }

    private void chooseTheme() {
        SharedPreferences appearance = getSharedPreferences("appearance", MODE_PRIVATE);
        int current = appearance.getInt("theme", 0);
        new AlertDialog.Builder(this).setTitle("Тема")
                .setSingleChoiceItems(new String[]{"Как в системе", "Светлая", "Тёмная"}, current, (d, i) -> {
                    d.dismiss();
                    if (current != i) applyTheme(i);
                }).setNegativeButton("Отмена", null).show();
    }

    private void chooseMonth() {
        if (busy) return;
        String[] names = new String[12];
        for (int i = 0; i < 12; i++)
            names[i] = month.withMonth(i + 1).format(DateTimeFormatter.ofPattern("LLLL", RU));
        new AlertDialog.Builder(this).setTitle("Месяц · " + month.getYear())
                .setItems(names, (d, i) -> pager.navigate(month.withMonth(i + 1)))
                .setNegativeButton("− Год", (d, i) -> pager.navigate(month.minusYears(1)))
                .setPositiveButton("+ Год", (d, i) -> pager.navigate(month.plusYears(1))).show();
    }

    private void add() {
        if (busy) return;
        AddPurchaseMenu.show(this, ui,
                () -> chat.launch(new Intent(this, ChatActivity.class)),
                this::manualPurchase,
                () -> openStatement.launch(new String[]{"application/pdf"}));
    }

    private void manualPurchase() {
        PurchaseForm form = new PurchaseForm(this, ui, history == null ? new JSONObject() : history,
                "", "", "Новая покупка", fields -> {
                    fields.put("request_id", UUID.randomUUID().toString());
                    submitManual(fields);
                });
        suggestions(form);
    }

    private void suggestions(PurchaseForm form) {
        FamilyApi client = api;
        executor.execute(() -> {
            try {
                JSONArray items = client.request("suggestions", null).optJSONArray("items");
                runOnUiThread(() -> {
                    if (!isDestroyed() && client == api) form.updateCatalog(items);
                });
            } catch (Exception ignored) {
                // The selected month's suggestions remain usable even on older servers.
            }
        });
    }
}
