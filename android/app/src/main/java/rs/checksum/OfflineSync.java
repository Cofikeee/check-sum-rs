package rs.checksum;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import androidx.lifecycle.MutableLiveData;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.time.YearMonth;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Foreground refreshes and the persisted job share one writer, so old GETs cannot undo a POST. */
public final class OfflineSync extends JobService {
    private static final int JOB = 72;
    private static final ExecutorService NETWORK = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    record Change(String session, YearMonth month, String id, String message) {}
    static final MutableLiveData<Change> updates = new MutableLiveData<>();
    private volatile JobParameters current;

    static boolean online(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = manager.getNetworkCapabilities(manager.getActiveNetwork());
        return network != null && network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    static void cancel(Context context) {
        context.getSystemService(JobScheduler.class).cancel(JOB);
    }

    private static void event(OfflineStore store, YearMonth month, String id, String message) {
        MAIN.post(() -> {
            if (store.active()) updates.setValue(new Change(store.api.session(), month, id, message));
        });
    }

    static void wake(OfflineStore store) {
        if (!store.active()) return;
        event(store, null, null, "");
        schedule(store.context);
        if (online(store.context)) NETWORK.execute(() -> {
            try {
                upload(store, store::active);
            } catch (Exception ignored) {
                // The durable job retries even if the activity closes during this request.
                event(store, null, null, "Отправка отложена");
            }
        });
    }

    private static void schedule(Context context) {
        try {
            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            if (scheduler.getPendingJob(JOB) != null) return;
            scheduler.schedule(new JobInfo.Builder(JOB, new ComponentName(context, OfflineSync.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                    .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
        } catch (IllegalStateException | SecurityException unavailable) {
            // The write has committed. Foreground retries must still run on restricted devices.
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        current = params;
        NETWORK.execute(() -> {
            boolean retry = false;
            try {
                FamilyApi api = FamilyApi.load(BankListener.prefs(this));
                if (api != null) {
                    OfflineStore store = new OfflineStore(this, api);
                    upload(store, () -> current == params && store.active());
                    retry = store.active() && sendable(store.queue());
                }
            } catch (Exception e) {
                retry = true;
            }
            boolean again = retry;
            MAIN.post(() -> {
                if (current != params) return;
                current = null;
                jobFinished(params, again);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (current == params) current = null;
        return true;
    }

    static boolean sendable(JSONArray queue) {
        for (int i = 0; i < queue.length(); i++) if (!queue.optJSONObject(i).has("error")) return true;
        return false;
    }

    // Serialize manual retry/removal with the network writer, including a response already in flight.
    static void resolve(OfflineStore store, String id, boolean retry) {
        NETWORK.execute(() -> {
            try {
                JSONArray queue = store.queue();
                for (int i = 0; i < queue.length(); i++) {
                    JSONObject item = queue.getJSONObject(i);
                    if (!id.equals(item.getString("id"))) continue;
                    item.remove("error");
                    item.remove("status");
                    store.replace(id, retry ? item : null);
                    if (retry) wake(store);
                    else event(store, null, null, "");
                    return;
                }
            } catch (Exception ignored) {
                event(store, null, null, "Не удалось изменить очередь");
            }
        });
    }

    private static void upload(OfflineStore store, BooleanSupplier active) throws Exception {
        if (!active.getAsBoolean()) return;
        JSONArray queue = store.queue();
        for (int i = 0; i < queue.length() && active.getAsBoolean(); i++) {
            JSONObject action = queue.getJSONObject(i);
            if (action.has("error")) continue;
            String path = action.getString("path");
            String id = action.getString("id");
            JSONObject result = action.optJSONObject("result");
            if (result == null) {
                try {
                    result = store.api.request(path, action.getJSONObject("body"));
                } catch (FamilyApi.Failure refused) {
                    if (SyncPolicy.needsCorrection(refused.status)) {
                        action.put("error", refused.getMessage()).put("status", refused.status);
                        store.replace(id, action);
                        event(store, null, id, refused.getMessage());
                    } else {
                        event(store, null, null, "Отправка отложена");
                    }
                    continue;
                }
                boolean valid = switch (path) {
                    case "purchases/delete" -> result.has("deleted");
                    case "statement" -> result.has("added") && result.has("month");
                    default -> result.has("id") && result.has("month");
                };
                if (!valid) throw new IOException();
                // A lost GET after a successful POST must retry the read only.
                store.replace(id, action.put("result", result));
            }
            YearMonth target = YearMonth.parse(result.optString("month", action.getString("month")));
            Set<YearMonth> affected = new LinkedHashSet<>();
            affected.add(target);
            if (result.has("previous_month")) affected.add(YearMonth.parse(result.getString("previous_month")));
            JSONObject previous = action.optJSONObject("original");
            if (previous != null) affected.add(YearMonth.parse(previous.getString("purchased").substring(0, 7)));
            JSONArray rows = action.getJSONObject("body").optJSONArray("purchases");
            for (int j = 0; rows != null && j < rows.length(); j++)
                affected.add(YearMonth.parse(rows.getJSONObject(j).getString("purchased").substring(0, 7)));
            for (YearMonth month : affected) {
                if (!active.getAsBoolean()) return;
                download(store, month);
            }
            store.replace(id, null);
            String text = switch (path) {
                case "purchases/delete" -> result.optBoolean("deleted") ? "В корзине на 30 дней" : "Запись уже удалена";
                case "purchases/edit" -> "Изменения сохранены";
                case "statement" -> "Добавлено: " + result.optInt("added") + " · Есть чек: "
                        + result.optInt("matched") + " · Повторы: " + result.optInt("duplicates");
                case "scan" -> result.optBoolean("upgraded") ? "Чек из чата обновлён по QR"
                        : result.optBoolean("duplicate") ? "Чек уже есть в истории" : "Чек сохранён";
                default -> result.optBoolean("duplicate") ? "Покупка уже есть в истории" : "Покупка сохранена";
            };
            event(store, target, id, text);
        }
    }

    private static JSONObject download(OfflineStore store, YearMonth target) throws Exception {
        JSONObject history = store.api.request("history?month=" + target, null);
        if (!target.toString().equals(history.optString("month")) || history.optJSONArray("entries") == null)
            throw new IOException();
        store.write("month-" + target, history);
        return history;
    }

    static void refresh(OfflineStore store, YearMonth viewed, boolean force, BooleanSupplier active,
                        Consumer<String> done) {
        NETWORK.execute(() -> {
            if (!active.getAsBoolean() || !store.active()) return;
            try {
                JSONArray queue = store.queue();
                if (sendable(queue)) schedule(store.context);
                if (!online(store.context)) throw new IOException();
                if (sendable(queue)) upload(store, () -> active.getAsBoolean() && store.active());
                if (!active.getAsBoolean() || !store.active()) return;
                JSONObject previous = store.read("sync");
                String revision = previous == null ? "" : previous.optString("revision");
                String path = revision.isEmpty() ? "sync" : "sync?since=" + URLEncoder.encode(revision, "UTF-8");
                JSONObject response;
                try {
                    response = store.api.request(path, null);
                } catch (FamilyApi.Failure failure) {
                    if (failure.status != 404) throw failure;
                    download(store, viewed);
                    event(store, viewed, null, "");
                    MAIN.post(() -> done.accept("Для полной синхронизации обнови сервер"));
                    return;
                }
                boolean changed = !response.getString("revision").equals(revision);
                JSONObject sync = changed ? response : previous;
                if (sync == null || sync.optJSONArray("months") == null) throw new IOException();
                Set<YearMonth> available = OfflineHistory.months(sync, "months");
                if (changed) {
                    Set<YearMonth> removed = OfflineHistory.months(previous, "months");
                    removed.removeAll(available);
                    for (YearMonth old : removed) store.write("month-" + old, null);
                    if (previous != null) sync.put("member", previous.optString("member"));
                }
                Set<YearMonth> pending = SyncPolicy.pending(viewed, available,
                        OfflineHistory.months(previous, "waiting"), changed, force || previous == null);
                if (changed && !force && pending.contains(viewed)) {
                    JSONObject cached = store.read("month-" + viewed);
                    if (cached != null && sync.getString("revision").equals(cached.optString("revision"))) {
                        sync.put("member", cached.optString("member"));
                        pending.remove(viewed);
                    }
                }
                if (changed || force) {
                    checkpoint(store, sync, pending);
                    event(store, null, null, "");
                }
                next(store, sync, pending, active, done);
            } catch (Exception failure) {
                failed(failure, done);
            }
        });
    }

    // Between months yield the writer to newly scanned receipts and other user actions.
    private static void next(OfflineStore store, JSONObject sync, Set<YearMonth> pending,
                             BooleanSupplier active, Consumer<String> done) {
        if (pending.isEmpty()) {
            MAIN.post(() -> done.accept(""));
            return;
        }
        NETWORK.execute(() -> {
            if (!active.getAsBoolean() || !store.active()) return;
            try {
                YearMonth target = pending.iterator().next();
                JSONObject history = download(store, target);
                pending.remove(target);
                sync.put("member", history.optString("member"));
                checkpoint(store, sync, pending);
                event(store, target, null, "");
                next(store, sync, pending, active, done);
            } catch (Exception failure) {
                failed(failure, done);
            }
        });
    }

    private static void checkpoint(OfflineStore store, JSONObject sync, Set<YearMonth> pending) throws Exception {
        JSONArray waiting = new JSONArray();
        for (YearMonth month : pending) waiting.put(month.toString());
        store.write("sync", sync.put("waiting", waiting));
    }

    private static void failed(Exception failure, Consumer<String> done) {
        MAIN.post(() -> done.accept(failure instanceof FamilyApi.Failure ? failure.getMessage()
                : "Нет связи с сервером"));
    }
}
