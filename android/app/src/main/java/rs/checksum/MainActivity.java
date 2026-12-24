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
import android.widget.TextView;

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
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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
                Intent data = result.getData();
                queued(YearMonth.parse(data.getStringExtra("month")), data.getStringExtra("request_id"));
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
            synchronize(true);
        }
        if (BankListener.LAST.equals(key) || BankListener.STATUS.equals(key)) bankSettings.refresh();
    };
    private Ui ui;
    private LinearLayout root;
    private LinearLayout page;

    public static final class Months extends ViewModel {
        final MonthCache<JSONObject> cache = new MonthCache<>();
        private String session;

        void bind(FamilyApi api) {
            if (api == null || !api.session().equals(session)) cache.clear();
            session = api == null ? null : api.session();
        }
    }

    private final ExecutorService readers = Executors.newFixedThreadPool(2);
    private MonthPager pager;
    private String member = "Семья";
    private OfflineStore store;
    private TextView status;
    private JSONArray queue = new JSONArray();
    private String connection = "", waitingFor;
    private int remaining;
    private volatile int syncId;
    private boolean syncing;
    private boolean shops;
    private ReceiptView receipts;
    private final Set<PriceDialog> priceDialogs = new HashSet<>();
    private boolean resumed;
    private final Runnable poll = this::pollHistory;
    private YearMonth month = YearMonth.now(OfflineStore.ZONE);
    private JSONObject history;
    private boolean busy;
    private boolean summary;
    private int generation;

    @Override protected void onCreate(Bundle saved) {
        setTheme(Ui.isDark(this) ? R.style.ReceiptsDark : R.style.ReceiptsLight);
        super.onCreate(saved);
        Months months = new ViewModelProvider(this).get(Months.class);
        cache = months.cache;
        ui = new Ui(this);
        receipts = receiptView();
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
        months.bind(api);
        OfflineSync.updates.observe(this, this::updated);
        if (api == null) {
            connect();
        } else {
            store = new OfflineStore(this, api);
            history = cache.get(month);
            home();
        }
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
        if (store != null) {
            reloadLocal();
            pollHistory();
        }
    }

    @Override protected void onPause() {
        resumed = false;
        syncId++;
        syncing = false;
        prefs.unregisterOnSharedPreferenceChangeListener(bankUpdates);
        root.removeCallbacks(poll);
        super.onPause();
    }

    @Override protected void onDestroy() {
        closePrices();
        receipts.close();
        readers.shutdown();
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
                login(client);
            } catch (IllegalArgumentException e) {
                toast("Введи HTTPS-адрес и ключ доступа");
            }
        });
    }

    private void login(FamilyApi client) {
        int current = ++generation;
        busy = true;
        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        spinner.setIndeterminate(true);
        root.addView(spinner, 0, new LinearLayout.LayoutParams(-1, ui.dp(6)));
        YearMonth target = month;
        executor.execute(() -> {
            try {
                JSONObject data = client.request("history?month=" + target, null);
                if (data.optJSONArray("entries") == null || !target.toString().equals(data.optString("month")))
                    throw new FamilyApi.Failure("Проверь адрес сервера");
                runOnUiThread(() -> {
                    if (isDestroyed() || current != generation) return;
                    busy = false;
                    root.removeView(spinner);
                    try {
                        client.save(prefs);
                    } catch (Exception e) {
                        toast("Не удалось сохранить ключ на устройстве");
                        return;
                    }
                    api = client;
                    new ViewModelProvider(this).get(Months.class).bind(api);
                    store = new OfflineStore(this, api);
                    history = data;
                    cache.put(target, data, SystemClock.elapsedRealtime());
                    home();
                    OfflineStore local = store;
                    readers.execute(() -> {
                        try {
                            local.write("month-" + target, data);
                        } catch (Exception e) {
                            runOnUiThread(() -> {
                                if (local == store && !isDestroyed()) toast("Не удалось сохранить историю на устройстве");
                            });
                        }
                        runOnUiThread(() -> {
                            if (local == store && !isDestroyed()) synchronize(false);
                        });
                    });
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || current != generation) return;
                    busy = false;
                    root.removeView(spinner);
                    new AlertDialog.Builder(this).setTitle("Не удалось подключиться")
                            .setMessage(error instanceof FamilyApi.Failure ? error.getMessage()
                                    : "Проверь интернет, адрес и доступность сервера.")
                            .setPositiveButton("Повторить", (d, i) -> login(client))
                            .setNegativeButton("Закрыть", null).show();
                });
            }
        });
    }

    private void disconnect() {
        generation++;
        syncId++;
        syncing = busy = false;
        root.removeCallbacks(poll);
        closePrices();
        receipts.close();
        pager = null;
        member = "Семья";
        cache.clear();
        shops = summary = false;
        BankSync.cancel(this);
        OfflineSync.cancel(this);
        prefs.edit().clear().apply();
        OfflineStore previous = store;
        store = null;
        readers.execute(previous::clear);
        history = null;
        api = null;
        queue = new JSONArray();
        connection = "";
        remaining = 0;
        waitingFor = null;
        connect();
    }

    private void selected(YearMonth target) {
        if (target.equals(month) || busy) return;
        month = target;
        waitingFor = null;
        history = cache.get(month);
        status();
        cache.centerOn(month);
        loadLocal(month, false);
        loadLocal(month.minusMonths(1), false);
        loadLocal(month.plusMonths(1), false);
        synchronize(false);
    }

    private void reloadLocal() {
        cache.invalidate();
        loadLocal(month, true);
        loadLocal(month.minusMonths(1), true);
        loadLocal(month.plusMonths(1), true);
    }

    private void loadLocal(YearMonth target, boolean force) {
        if (store == null || (!force && cache.fresh(target, SystemClock.elapsedRealtime()))) return;
        MonthCache.Ticket ticket = cache.begin(target, force);
        if (ticket == null) return;
        OfflineStore local = store;
        JSONObject previous = cache.get(target);
        readers.execute(() -> {
            if (ticket.cancelled) return;
            try {
                JSONObject sync = local.read("sync");
                JSONArray actions = local.queue();
                JSONObject data = OfflineHistory.project(target, local.read("month-" + target), sync, actions);
                boolean changed = data != null && (previous == null || !previous.toString().equals(data.toString()));
                if (ticket.cancelled) return;
                runOnUiThread(() -> {
                    if (isDestroyed() || local != store || !cache.finish(target, ticket)) return;
                    if (data != null) cache.put(target, changed ? data : previous, SystemClock.elapsedRealtime());
                    if (changed || (previous == null && data == null)) pager.update(target, data == null);
                    if (!target.equals(month)) return;
                    queue = actions;
                    JSONArray waiting = sync == null ? null : sync.optJSONArray("waiting");
                    remaining = waiting == null ? 0 : waiting.length();
                    history = cache.get(month);
                    if (history != null) {
                        if (!history.optString("member").isEmpty()) member = history.optString("member");
                        if (changed) receipts.update(history);
                    }
                    status();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || local != store || !cache.finish(target, ticket)) return;
                    if (target.equals(month)) {
                        connection = "Не удалось прочитать сохранённые данные";
                        status();
                        pager.update(target, previous == null);
                    }
                });
            }
        });
    }

    private void updated(OfflineSync.Change change) {
        if (store == null || !api.session().equals(change.session())) return;
        if (change.id() == null && change.month() != null) {
            if (Math.abs(month.until(change.month(), java.time.temporal.ChronoUnit.MONTHS)) <= 1)
                loadLocal(change.month(), true);
            return;
        }
        if (change.id() != null && change.id().equals(waitingFor)) {
            waitingFor = null;
            if (change.month() != null) pager.navigate(change.month());
            toast(change.message());
        } else if (change.id() == null && !change.message().isEmpty()) connection = change.message();
        reloadLocal();
        if (change.id() != null) synchronize(false);
    }

    private void schedulePoll() {
        root.removeCallbacks(poll);
        if (resumed && !busy && pager != null && !syncing)
            root.postDelayed(poll, history != null && history.optBoolean("pending") ? 4000 : 15000);
    }

    private void pollHistory() { synchronize(false); }

    private void synchronize(boolean force) {
        if (!resumed || busy || store == null) return;
        root.removeCallbacks(poll);
        int request = ++syncId;
        syncing = true;
        if (force) {
            connection = "Обновляем…";
            status();
        }
        OfflineSync.refresh(store, month, force, () -> request == syncId, error -> {
            if (isDestroyed() || request != syncId) return;
            syncing = false;
            connection = error;
            if (error.isEmpty()) remaining = 0;
            status();
            schedulePoll();
        });
    }

    private void status() {
        if (pager == null) return;
        int failed = 0;
        for (int i = 0; i < queue.length(); i++) if (queue.optJSONObject(i).has("error")) failed++;
        String text = connection;
        if (text.isEmpty() && syncing && remaining > 0) text = "Сохраняем историю на телефоне…";
        if (history != null && history.optBoolean("incomplete")) text = "История загружена не полностью";
        if (queue.length() > 0) {
            if (!text.isEmpty()) text += " · ";
            text += failed > 0 ? "Проверь записи (" + failed + ")" : "В очереди " + queue.length();
            text += "  ›";
        }
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private ReceiptView receiptView() {
        return new ReceiptView(this, ui, this::deletePurchase, this::editPurchase,
                this::showQueue, this::showDuplicates, line -> openPrices(month, line));
    }

    private void openPrices(YearMonth target, PriceLinks.Line line) {
        if (api == null) return;
        PriceDialog prices = new PriceDialog(this, ui, api, executor, receiptView());
        priceDialogs.add(prices);
        prices.show(target, line, () -> priceDialogs.remove(prices));
    }

    private void closePrices() {
        for (PriceDialog dialog : new HashSet<>(priceDialogs)) dialog.close();
        priceDialogs.clear();
    }

    private void deletePurchase(JSONObject row) { deletePurchase(row, null); }

    private void deletePurchase(JSONObject row, String replace) {
        if (api == null || busy) return;
        closePrices();
        Map<String, Object> key = new HashMap<>();
        key.put("id", row.optLong("id"));
        key.put("manual", row.optBoolean("manual"));
        key.put("version", row.optLong("version"));
        receipts.close();
        submit("purchases/delete", new JSONObject(key), row, replace);
    }

    private void editPurchase(JSONObject row) {
        if (api == null || busy) return;
        closePrices();
        receipts.close();
        new PurchaseEditor(this, ui, api, executor).show(row, body -> submit("purchases/edit", body, row));
    }

    private void showDuplicates() {
        if (api == null || busy) return;
        closePrices();
        receipts.close();
        new DuplicateReview(this, ui, api, executor).show(() -> synchronize(true));
    }

    private void submit(String path, JSONObject body, JSONObject original) {
        submit(path, body, original, null);
    }

    private void submit(String path, JSONObject body, JSONObject original, String replace) {
        if (store == null || busy) return;
        OfflineStore local = store;
        busy = true;
        pager.enable(false);
        readers.execute(() -> {
            try {
                JSONObject saved = local.enqueue(path, body, original, replace);
                runOnUiThread(() -> {
                    if (isDestroyed() || store != local) return;
                    busy = false;
                    pager.enable(true);
                    queued(YearMonth.parse(saved.optString("month")), saved.optString("request_id"));
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || store != local) return;
                    busy = false;
                    pager.enable(true);
                    new AlertDialog.Builder(this).setTitle("Не удалось сохранить на устройстве")
                            .setMessage(error instanceof FamilyApi.Failure ? error.getMessage()
                                    : "Проверь свободное место и повтори попытку.")
                            .setNegativeButton("Отмена", null)
                            .setPositiveButton("Повторить", (d, i) -> submit(path, body, original, replace)).show();
                    schedulePoll();
                });
            }
        });
    }

    private void queued(YearMonth target, String id) {
        summary = false;
        pager.showHistory();
        pager.navigate(target);
        waitingFor = id;
        OfflineSync.Change latest = OfflineSync.updates.getValue();
        if (id != null && latest != null && id.equals(latest.id()) && api.session().equals(latest.session())) {
            updated(latest);
            return;
        }
        reloadLocal();
        if (!OfflineSync.online(this)) toast("Сохранено на телефоне. Отправим, когда появится сеть");
        schedulePoll();
    }

    private void submitScan(String url) {
        submit("scan", new JSONObject(Collections.singletonMap("url", url)), null);
    }

    private void showQueue() {
        if (store == null || busy) return;
        closePrices();
        receipts.close();
        new OfflineQueueDialog(this, store, readers, (action, row) -> {
            String id = action.optString("id");
            if (action.optString("path").equals("purchases/delete")) deletePurchase(row, id);
            else new PurchaseEditor(this, ui, api, executor).show(row,
                    patch -> submit("purchases/edit", patch, row, id));
        }, () -> synchronize(true)).show(queue);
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
        if (history != null) member = history.optString("member", member);
        LinearLayout title = toolbar(root, () -> synchronize(true));
        ui.icon(title, R.drawable.ic_more, "Настройки · " + member, this::settings);
        status = ui.label(root, "", 14, ui.value, true);
        status.setVisibility(View.GONE);
        status.setFocusable(true);
        ui.pad(status, 18, 8);
        status.setOnClickListener(v -> showQueue());
        pager = new MonthPager(root, ui, receipts, cache, month, summary, shops,
                this::selected, this::chooseMonth, () -> synchronize(true),
                target -> openPrices(target, null));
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
                    submit("statement", body, null)).show();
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
                .setItems(new String[]{"Тема", "Очередь отправки", "Проверить дубли", "Уведомления банка",
                        "Расходы GPT", "Сохранить копию базы", "Обновление приложения", "Корзина", "Подключение и выход"},
                        (d, i) -> {
                            if (i == 0) chooseTheme();
                            else if (i == 1) showQueue();
                            else if (i == 2) showDuplicates();
                            else if (i == 3) bankSettings.show();
                            else if (i == 4) new UsageDialog(this, ui, api, executor).show();
                            else if (i == 5) backup();
                            else if (i == 6) new AppUpdate(this, ui, api, executor).check();
                            else if (i == 7) new TrashDialog(this, ui, api, executor, () -> synchronize(true)).show();
                            else new AlertDialog.Builder(this).setTitle("Подключение")
                                    .setMessage(api.server + "\n\nПри выходе с телефона удалятся сохранённая история, "
                                            + "черновик чата и все неотправленные изменения."
                                            + (BankSync.pending(prefs) + queue.length() > 0
                                            ? "\nВ очереди есть неотправленные записи." : ""))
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
                    fields.putIfAbsent("purchased", LocalDate.now(OfflineStore.ZONE).toString());
                    fields.put("request_id", UUID.randomUUID().toString());
                    submit("manual", new JSONObject(fields), null);
                });
        suggestions(form);
    }

    private void suggestions(PurchaseForm form) {
        OfflineStore local = store;
        executor.execute(() -> {
            try {
                JSONObject cached = local.read("suggestions");
                if (cached != null) runOnUiThread(() -> {
                    if (!isDestroyed() && local == store) form.updateCatalog(cached.optJSONArray("items"));
                });
                if (!OfflineSync.online(this)) return;
                JSONObject response = local.api.request("suggestions", null);
                local.write("suggestions", response);
                runOnUiThread(() -> {
                    if (!isDestroyed() && local == store) form.updateCatalog(response.optJSONArray("items"));
                });
            } catch (Exception ignored) {
                // The selected month's suggestions remain usable even on older servers.
            }
        });
    }
}
