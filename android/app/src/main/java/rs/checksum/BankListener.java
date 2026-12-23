package rs.checksum;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.Map;

public final class BankListener extends NotificationListenerService {
    static final String BANK = "bank.package", LABEL = "bank.label", AUTO = "bank.auto";
    static final String LAST = "bank.last", STATUS = "bank.status", PREFIX = "bank.pending.";
    static final String REFRESH = "bank.refresh";

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("family", Context.MODE_PRIVATE);
    }

    // Listener callbacks and the settings dialog both run on the main thread.
    private static WeakReference<BankListener> connected = new WeakReference<>(null);

    @Override public void onListenerConnected() {
        connected = new WeakReference<>(this);
    }

    @Override public void onListenerDisconnected() {
        if (connected.get() == this) connected.clear();
    }

    @Override public void onDestroy() {
        if (connected.get() == this) connected.clear();
        super.onDestroy();
    }

    private static Map<String, String> purchase(StatusBarNotification sbn, String bank) {
        // Filter by package before inspecting any notification content.
        if (sbn == null || bank.isEmpty() || !bank.equals(sbn.getPackageName())) return null;
        Notification note = sbn.getNotification();
        if (note.extras == null || (note.flags & (Notification.FLAG_GROUP_SUMMARY | Notification.FLAG_ONGOING_EVENT)) != 0)
            return null;
        CharSequence title = note.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = note.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (text == null || text.length() == 0) text = note.extras.getCharSequence(Notification.EXTRA_TEXT);
        if (title == null || text == null) return null;
        long time = note.when > 0 && Math.abs(sbn.getPostTime() - note.when) < 86400000L
                ? note.when : sbn.getPostTime();
        return BankPush.parse(bank, title.toString(), text.toString(), time);
    }

    /** Explicit local preview only. Never replay old pushes when the service reconnects. */
    static String checkActive(SharedPreferences prefs) {
        BankListener listener = connected.get();
        if (listener == null || !prefs.contains("server")) return "Подожди подключения к уведомлениям";
        String bank = prefs.getString(BANK, "");
        StatusBarNotification[] active;
        try {
            active = listener.getActiveNotifications();
        } catch (SecurityException | IllegalStateException unavailable) {
            return "Проверь доступ к уведомлениям в Android";
        }
        if (active == null) return "Уведомления пока недоступны";
        Map<String, String> latest = null;
        long time = 0;
        boolean found = false;
        for (StatusBarNotification sbn : active) {
            if (sbn == null || !bank.equals(sbn.getPackageName())) continue;
            found = true;
            if (sbn.getPostTime() <= time) continue;
            Map<String, String> fields = purchase(sbn, bank);
            if (fields != null) {
                latest = fields;
                time = sbn.getPostTime();
            }
        }
        if (latest == null) return found ? "В открытых уведомлениях банка покупка не распознана"
                : "Нет открытых уведомлений выбранного банка";
        if (!prefs.getBoolean(AUTO, false)) {
            prefs.edit().putString(LAST, new JSONObject(latest).toString())
                    .putString(STATUS, "Проверка · покупка не отправлена").apply();
        }
        return null;
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        SharedPreferences prefs = prefs(this);
        if (!prefs.contains("server")) return;
        Map<String, String> fields = purchase(sbn, prefs.getString(BANK, ""));
        if (fields == null) return;
        String item = new JSONObject(fields).toString();
        SharedPreferences.Editor edit = prefs.edit().putString(LAST, item);
        if (!prefs.getBoolean(AUTO, false)) {
            edit.putString(STATUS, "Проверка · покупка не отправлена").apply();
            return;
        }
        edit.putString(PREFIX + fields.get("request_id"), item)
                .putString(STATUS, "Ожидает отправки").apply();
        BankSync.schedule(this);
    }
}
