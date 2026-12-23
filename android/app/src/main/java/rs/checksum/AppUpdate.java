package rs.checksum;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.core.content.FileProvider;
import androidx.core.content.pm.PackageInfoCompat;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import javax.net.ssl.HttpsURLConnection;

final class AppUpdate {
    private final Activity owner;
    private final Ui ui;
    private final FamilyApi api;
    private final ExecutorService executor;
    private AlertDialog dialog;
    private LinearLayout panel;
    private Future<?> task;

    AppUpdate(Activity owner, Ui ui, FamilyApi api, ExecutorService executor) {
        this.owner = owner;
        this.ui = ui;
        this.api = api;
        this.executor = executor;
    }

    record Release(long code, String name, long size, String sha256) {
        Release {
            if (code <= 0 || !name.matches("[0-9]+(?:\\.[0-9]+){1,3}") || size <= 0
                    || size > 128 * 1024 * 1024 || !sha256.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException();
        }
    }

    void check() {
        ScrollView scroll = new ScrollView(owner);
        panel = ui.box(scroll, false);
        ui.pad(panel, 20, 12);
        dialog = new AlertDialog.Builder(owner).setTitle("Обновление приложения").setView(scroll)
                .setNegativeButton("Закрыть", null).show();
        dialog.setOnDismissListener(d -> task.cancel(true));
        message("Проверяем обновления…");
        task = executor.submit(() -> {
            try {
                JSONObject data = api.request("android", null);
                Release release = new Release(data.getLong("code"), data.getString("name"),
                        data.getLong("size"), data.getString("sha256"));
                PackageInfo current = owner.getPackageManager().getPackageInfo(owner.getPackageName(), 0);
                post(() -> {
                    if (release.code <= PackageInfoCompat.getLongVersionCode(current)) {
                        message("У тебя версия " + current.versionName + ". Обновлений нет.");
                        return;
                    }
                    message("У тебя версия " + current.versionName + ". Доступна версия " + release.name + ".");
                    action(String.format(Ui.RU, "Скачать · %.1f МБ", release.size / 1048576.0),
                            () -> download(release));
                });
            } catch (Exception e) {
                post(() -> message("Не удалось проверить обновления. Проверь подключение и попробуй позже."));
            }
        });
    }

    private void post(Runnable render) {
        owner.runOnUiThread(() -> {
            if (!owner.isFinishing() && !owner.isDestroyed() && dialog.isShowing()) render.run();
        });
    }

    private void message(String text) {
        panel.removeAllViews();
        ui.label(panel, text, 16, ui.ink, false);
    }

    private void action(String text, Runnable run) {
        ui.gap(panel, 12);
        ui.button(panel, text, true, run).setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
    }

    private void download(Release release) {
        message("Скачиваем и проверяем версию " + release.name + "…");
        task = executor.submit(() -> {
            try {
                File apk = fetch(release);
                post(() -> ready(apk, release.name));
            } catch (FamilyApi.Failure e) {
                post(() -> message(e.getMessage()));
            } catch (Exception e) {
                post(() -> message("Не удалось скачать обновление. Проверь подключение и свободное место."));
            }
        });
    }

    private File fetch(Release release) throws Exception {
        HttpsURLConnection http = api.connection("android/apk");
        try {
            http.setRequestProperty("Accept-Encoding", "identity");
            if (http.getResponseCode() != 200)
                throw new FamilyApi.Failure("Сборка пока недоступна. Попробуй позже.");
            File directory = new File(owner.getCacheDir(), "updates");
            Files.createDirectories(directory.toPath());
            File temp = File.createTempFile("download-", ".apk", owner.getCacheDir());
            try {
                try (InputStream input = http.getInputStream(); OutputStream out = new FileOutputStream(temp)) {
                    copyChecked(input, out, release);
                }
                verifyPackage(temp, release);
                File apk = new File(directory, release.sha256 + ".apk");
                Files.move(temp.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE);
                File[] old = directory.listFiles(file -> !file.equals(apk) && file.getName().endsWith(".apk"));
                if (old != null) for (File file : old) file.delete();
                return apk;
            } finally {
                Files.deleteIfExists(temp.toPath());
            }
        } finally {
            http.disconnect();
        }
    }

    static void copyChecked(InputStream input, OutputStream out, Release release) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[32768];
        long count = 0;
        int n;
        while ((n = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            count += n;
            if (count > release.size) throw new FamilyApi.Failure("Размер обновления не совпадает.");
            digest.update(buffer, 0, n);
            out.write(buffer, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
        if (count != release.size || !release.sha256.equals(hex.toString()))
            throw new FamilyApi.Failure("Файл обновления повреждён. Попробуй скачать его заново.");
    }

    @SuppressWarnings("deprecation")
    private void verifyPackage(File apk, Release release) throws Exception {
        PackageManager pm = owner.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo installed = pm.getPackageInfo(owner.getPackageName(), flags);
        PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        if (candidate == null || !installed.packageName.equals(candidate.packageName)
                || release.code <= PackageInfoCompat.getLongVersionCode(installed)
                || release.code != PackageInfoCompat.getLongVersionCode(candidate)
                || !release.name.equals(candidate.versionName))
            throw new FamilyApi.Failure("Пакет или версия не совпадают. Установка отменена.");
        if (!sameSigners(signers(installed), signers(candidate)))
            throw new FamilyApi.Failure("Подпись обновления не совпадает с установленной версией.");
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signers(PackageInfo info) {
        if (Build.VERSION.SDK_INT < 28) return info.signatures;
        return info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
    }

    static <T> boolean sameSigners(T[] installed, T[] candidate) {
        return installed != null && candidate != null && installed.length > 0
                && installed.length == candidate.length
                && new HashSet<>(Arrays.asList(installed)).equals(new HashSet<>(Arrays.asList(candidate)));
    }

    private void ready(File apk, String name) {
        if (owner.getPackageManager().canRequestPackageInstalls()) {
            message("Версия " + name + " проверена. Подтверди установку в Android.");
        } else {
            message("В настройках Android разреши приложению «Наши чеки» устанавливать приложения из этого источника. "
                    + "Затем вернись и нажми «Установить». После обновления разрешение можно отключить.");
            action("Открыть настройки", () -> {
                try {
                    owner.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + owner.getPackageName())));
                } catch (RuntimeException e) {
                    message("Не удалось открыть настройки. Разреши установку из этого источника в настройках Android и снова проверь обновления.");
                }
            });
        }
        action("Установить", () -> {
            if (!owner.getPackageManager().canRequestPackageInstalls()) {
                ready(apk, name);
                return;
            }
            if (!apk.isFile()) {
                message("Файл обновления удалён. Скачай его заново.");
                return;
            }
            try {
                Uri uri = FileProvider.getUriForFile(owner, owner.getPackageName() + ".updates", apk);
                owner.startActivity(new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                dialog.dismiss();
            } catch (RuntimeException e) {
                message("Не удалось открыть установщик Android. Проверь разрешение на установку.");
            }
        });
    }
}
