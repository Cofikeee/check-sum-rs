package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Map;
import java.util.TreeMap;

import static rs.checksum.BankListener.*;
import static rs.checksum.Ui.*;

final class BankSettings {
    private final Activity owner;
    private final Ui ui;
    private final SharedPreferences prefs;
    private AlertDialog dialog;

    BankSettings(Activity owner, Ui ui) {
        this.owner = owner;
        this.ui = ui;
        prefs = prefs(owner);
    }

    private boolean granted() {
        if (android.os.Build.VERSION.SDK_INT < 27)
            return androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(owner)
                    .contains(owner.getPackageName());
        return owner.getSystemService(NotificationManager.class)
                .isNotificationListenerAccessGranted(new ComponentName(owner, BankListener.class));
    }

    void resumed() {
        if (dialog != null && dialog.isShowing()) show();
    }

    void refresh() {
        if (dialog != null && dialog.isShowing() && dialog.getWindow() != null
                && dialog.getWindow().getDecorView().hasWindowFocus()) show();
    }

    void show() {
        if (dialog != null) dialog.dismiss();
        boolean enabled = prefs.getBoolean(AUTO, false);
        boolean selected = prefs.contains(BANK);
        ScrollView scroll = new ScrollView(owner);
        LinearLayout box = ui.box(scroll, false);
        ui.pad(box, 20, 10);
        ui.label(box, "Android даёт доступ ко всем уведомлениям. Приложение читает только уведомления выбранного банка. Коды и переводы пропускаются.", 14, ui.muted, false);
        ui.gap(box, 14);
        action(box, prefs.getString(LABEL, "Выбрать банк"), !selected, this::choose);
        if (selected) {
            ui.label(box, prefs.getString(BANK, ""), 12, ui.muted, false);
            ui.gap(box, 12);
            boolean access = granted();
            action(box, access ? "Доступ разрешён · настройки" : "Разрешить доступ в Android", !access,
                    () -> owner.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
            ui.gap(box, 12);
            ui.label(box, enabled ? "Автозапись" : "Режим проверки", 17, ui.ink, true);
            ui.label(box, enabled ? "Покупки отправляются в семейный бюджет. Если есть чек, учитывается только он."
                    : "Покупки остаются на телефоне и не входят в бюджет. Нажми «Проверить», чтобы найти последнее списание в открытых уведомлениях банка.", 14, ui.muted, false);
            String last = prefs.getString(LAST, "");
            if (!last.isEmpty()) {
                try {
                    JSONObject item = new JSONObject(last);
                    LinearLayout card = ui.card(box, ui.paper);
                    ui.label(card, item.getString("merchant"), 16, ui.ink, true);
                    ui.label(card, item.getString("amount").replace('.', ',') + " " + item.getString("currency")
                            + "  ·  " + item.getString("purchased"), 14, ui.value, true);
                    ui.label(card, prefs.getString(STATUS, ""), 13, ui.muted, false);
                    if (!enabled) {
                        ui.gap(card, 8);
                        ui.label(card, "При включении можно добавить эту покупку.", 13, ui.muted, false);
                    }
                } catch (Exception ignored) { /* No preview */ }
            }
            int pending = BankSync.pending(prefs);
            if (pending != 0) ui.label(box, "В очереди: " + pending, 14, ui.value, true);
            ui.gap(box, 12);
            if (enabled || access) {
                action(box, enabled ? "Перейти к проверке" : "Включить автозапись", !enabled, () -> {
                    if (enabled) {
                        prefs.edit().putBoolean(AUTO, false).apply();
                        BankSync.cancel(owner);
                        show();
                    } else confirm(last);
                });
            }
            action(box, "Отключить банк", false, () -> change(null, null));
        }
        boolean preview = selected && !enabled && granted();
        dialog = new AlertDialog.Builder(owner).setTitle("Уведомления банка").setView(scroll)
                .setNegativeButton("Закрыть", null).setPositiveButton(preview ? "Проверить" : "Обновить", (d, i) -> {
                    if (preview) {
                        String error = checkActive(prefs);
                        if (error != null) Toast.makeText(owner, error, Toast.LENGTH_LONG).show();
                    }
                    show();
                }).show();
    }

    private void action(LinearLayout box, String text, boolean primary, Runnable run) {
        ui.button(box, text, primary, run).setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        ui.gap(box, 5);
    }

    private void confirm(String last) {
        AlertDialog.Builder prompt = new AlertDialog.Builder(owner).setTitle("Добавлять покупки автоматически?")
                .setMessage("На семейный сервер уйдут магазин, сумма, валюта, дата и идентификатор покупки. Совпадения с чеками исключаются. Сохранённая очередь возобновится.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Только новые", (d, i) -> enable(null));
        if (!last.isEmpty()) prompt.setNeutralButton("Включая последнюю", (d, i) -> enable(last));
        prompt.show();
    }

    private void enable(String last) {
        SharedPreferences.Editor edit = prefs.edit().putBoolean(AUTO, true);
        if (last != null) {
            try {
                edit.putString(PREFIX + new JSONObject(last).getString("request_id"), last)
                        .putString(STATUS, "Ожидает отправки");
            } catch (Exception ignored) { /* No preview */ }
        }
        edit.apply();
        BankSync.schedule(owner);
        show();
    }

    private void choose() {
        PackageManager pm = owner.getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, String> choices = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (var info : pm.queryIntentActivities(intent, 0)) {
            String pkg = info.activityInfo.packageName;
            if (!pkg.equals(owner.getPackageName())) choices.put(info.loadLabel(pm) + "\n" + pkg, pkg);
        }
        String[] rows = choices.keySet().toArray(new String[0]);
        new AlertDialog.Builder(owner).setTitle("Приложение банка").setItems(rows, (d, i) ->
                change(choices.get(rows[i]), rows[i].split("\n")[0])).setNegativeButton("Назад", null).show();
    }

    private void change(String pkg, String label) {
        if (pkg != null && pkg.equals(prefs.getString(BANK, ""))) return;
        Runnable apply = () -> {
            BankSync.cancel(owner);
            SharedPreferences.Editor edit = prefs.edit();
            for (String key : prefs.getAll().keySet()) if (key.startsWith("bank.")) edit.remove(key);
            if (pkg != null) edit.putString(BANK, pkg).putString(LABEL, label);
            edit.apply();
            show();
            if (pkg == null && granted()) owner.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        };
        if (BankSync.pending(prefs) == 0) apply.run();
        else new AlertDialog.Builder(owner).setMessage("Удалить неотправленные покупки этого банка?")
                .setNegativeButton("Отмена", null).setPositiveButton("Удалить", (d, i) -> apply.run()).show();
    }
}
