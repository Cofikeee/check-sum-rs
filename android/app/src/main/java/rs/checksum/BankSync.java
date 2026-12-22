package rs.checksum;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static rs.checksum.BankListener.*;

/** Only normalized purchases are queued, with a stable request ID across retries. */
public final class BankSync extends JobService {
    private static final int ID = 71;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean stopped;

    static int pending(SharedPreferences prefs) {
        int count = 0;
        for (String key : prefs.getAll().keySet()) if (key.startsWith(PREFIX)) count++;
        return count;
    }

    static void schedule(Context context) {
        SharedPreferences p = prefs(context);
        if (!p.getBoolean(AUTO, false) || pending(p) == 0) return;
        JobScheduler manager = context.getSystemService(JobScheduler.class);
        if (manager.getPendingJob(ID) != null) return;
        manager.schedule(new JobInfo.Builder(ID, new ComponentName(context, BankSync.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
    }

    static void cancel(Context context) {
        context.getSystemService(JobScheduler.class).cancel(ID);
    }

    @Override public boolean onStartJob(JobParameters params) {
        stopped = false;
        worker.execute(() -> {
            SharedPreferences p = prefs(this);
            String bank = p.getString(BANK, "");
            boolean retry = false;
            try {
                FamilyApi client = FamilyApi.load(p);
                if (client != null && !bank.isEmpty() && p.getBoolean(AUTO, false)) {
                    List<String> keys = new ArrayList<>();
                    JSONArray items = new JSONArray();
                    for (var row : p.getAll().entrySet()) {
                        if (!row.getKey().startsWith(PREFIX)) continue;
                        keys.add(row.getKey());
                        items.put(new JSONObject((String) row.getValue()));
                        if (keys.size() == 40) break;
                    }
                    if (items.length() > 0 && !stopped && p.getBoolean(AUTO, false)) {
                        JSONObject result = client.request("statement", new JSONObject().put("purchases", items));
                        if (!result.has("added")) throw new IllegalStateException();
                        if (bank.equals(p.getString(BANK, "")) && !stopped) {
                            SharedPreferences.Editor edit = p.edit();
                            for (String key : keys) edit.remove(key);
                            edit.putString(STATUS, "Добавлено: " + result.optInt("added") + " · Совпадений: "
                                    + (result.optInt("matched") + result.optInt("duplicates")))
                                    .putLong(REFRESH, System.currentTimeMillis()).apply();
                        }
                    }
                }
            } catch (Exception ignored) {
                if (!stopped && bank.equals(p.getString(BANK, ""))) {
                    p.edit().putString(STATUS, "Отправка отложена · повторим автоматически").apply();
                    retry = true;
                }
            }
            if (!stopped) jobFinished(params, retry || (p.getBoolean(AUTO, false) && pending(p) > 0));
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        stopped = true;
        return prefs(this).getBoolean(AUTO, false);
    }

    @Override public void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
