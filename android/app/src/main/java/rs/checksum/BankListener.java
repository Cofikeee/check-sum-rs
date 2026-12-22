package rs.checksum;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.util.Map;

public final class BankListener extends NotificationListenerService {
    static final String BANK = "bank.package", LABEL = "bank.label", AUTO = "bank.auto";
    static final String LAST = "bank.last", STATUS = "bank.status", PREFIX = "bank.pending.";
    static final String REFRESH = "bank.refresh";

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("family", Context.MODE_PRIVATE);
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        SharedPreferences prefs = prefs(this);
        // Reject other apps before accessing notification fields. Never read past notifications.
        if (sbn == null || !prefs.contains("server") ||
                !sbn.getPackageName().equals(prefs.getString(BANK, ""))) return;
        Notification note = sbn.getNotification();
        if (note.extras == null || (note.flags & (Notification.FLAG_GROUP_SUMMARY | Notification.FLAG_ONGOING_EVENT)) != 0)
            return;
        CharSequence title = note.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = note.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (text == null || text.length() == 0) text = note.extras.getCharSequence(Notification.EXTRA_TEXT);
        if (title == null || text == null) return;
        long time = note.when > 0 && Math.abs(sbn.getPostTime() - note.when) < 86400000L
                ? note.when : sbn.getPostTime();
        Map<String, String> fields = BankPush.parse(sbn.getPackageName(), title.toString(), text.toString(), time);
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
