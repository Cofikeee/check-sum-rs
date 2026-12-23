package rs.checksum;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.UUID;

/** Each login gets its own directory. Only ciphertext reaches the filesystem, including temporary files. */
final class OfflineStore {
    private static final Object LOCK = new Object();
    static final ZoneId ZONE = ZoneId.of("Europe/Belgrade");
    final Context context;
    final FamilyApi api;
    private final File directory;

    OfflineStore(Context context, FamilyApi api) {
        this.context = context.getApplicationContext();
        this.api = api;
        directory = new File(this.context.getNoBackupFilesDir(), "offline-" + hash(api.session()));
    }

    private static String hash(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }

    boolean active() { return api.active(BankListener.prefs(context)); }

    private void checkLogin() throws FamilyApi.Failure {
        if (!active()) throw new FamilyApi.Failure("Подключение изменилось");
    }

    private String binding(String name) { return "offline/" + api.session() + "/" + name; }

    JSONObject read(String name) throws Exception {
        synchronized (LOCK) {
            checkLogin();
            File file = new File(directory, hash(name));
            if (!file.exists()) return null;
            return new JSONObject(OfflineCipher.decrypt(FamilyApi.key(), binding(name),
                    Files.readAllBytes(file.toPath())));
        }
    }

    void write(String name, JSONObject data) throws Exception {
        synchronized (LOCK) {
            checkLogin();
            File file = new File(directory, hash(name));
            if (data == null) {
                Files.deleteIfExists(file.toPath());
                return;
            }
            Files.createDirectories(directory.toPath());
            byte[] bytes = OfflineCipher.encrypt(FamilyApi.key(), binding(name), data.toString());
            File staging = new File(directory, "write.tmp");
            try {
                try (FileOutputStream out = new FileOutputStream(staging)) {
                    out.write(bytes);
                    out.getFD().sync();
                }
                checkLogin();
                Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                staging.delete();
            }
        }
    }

    void updateVisibility(String name, String key, boolean hidden, OffsetDateTime hiddenAt) throws Exception {
        synchronized (LOCK) {
            JSONObject data = read(name);
            if (data == null) return;
            JSONArray items = data.getJSONArray("catalogue");
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                if (key.equals(item.getString("key"))) {
                    item.put("hidden", hidden);
                    if (hidden && hiddenAt != null) item.put("hidden_at", hiddenAt.toString());
                    else item.remove("hidden_at");
                    write(name, data);
                    return;
                }
            }
        }
    }

    void clear() {
        synchronized (LOCK) {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) file.delete();
            directory.delete();
        }
    }

    JSONArray queue() throws Exception {
        JSONObject pending = read("queue");
        return pending == null ? new JSONArray() : pending.getJSONArray("items");
    }

    JSONObject enqueue(String path, JSONObject fields) throws Exception {
        return enqueue(path, fields, null, null);
    }

    JSONObject enqueue(String path, JSONObject fields, JSONObject original, String replace) throws Exception {
        LocalDateTime now = LocalDateTime.now(ZONE).withNano(0);
        JSONObject body = new JSONObject(fields.toString());
        String id = body.optString("request_id", UUID.randomUUID().toString());
        String date = now.toLocalDate().toString();
        switch (path) {
            case "manual" -> {
                date = body.optString("purchased", date);
                body.put("purchased", date).put("request_id", id);
            }
            case "chat/purchases" -> {
                id = body.getString("request_id");
                date = body.getString("purchased");
            }
            case "scan" -> id = hash(path + "/" + body.getString("url"));
            case "statement" -> {
                JSONArray rows = body.getJSONArray("purchases");
                date = rows.getJSONObject(0).getString("purchased");
                StringBuilder ids = new StringBuilder("statement");
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    ids.append('/').append(row.getString("request_id"));
                    if (row.getString("purchased").compareTo(date) > 0) date = row.getString("purchased");
                }
                id = hash(ids.toString());
            }
            case "purchases/edit", "purchases/delete" -> {
                if (original == null) throw new IllegalArgumentException();
                date = body.optString("date", original.getString("purchased")).substring(0, 10);
                if (path.equals("purchases/edit")) body.put("request_id", id);
            }
            default -> throw new IllegalArgumentException();
        }
        UUID.fromString(id);
        String month = YearMonth.parse(date.substring(0, 7)).toString();
        JSONObject action = new JSONObject().put("id", id).put("path", path).put("body", body)
                .put("month", month).put("created", now.toString()).put("original", original);
        synchronized (LOCK) {
            JSONArray items = queue();
            if (replace != null) {
                int old = index(items, replace);
                if (old < 0 || !items.getJSONObject(old).has("error"))
                    throw new FamilyApi.Failure("Очередь изменилась. Проверь актуальную запись");
                items.remove(old);
            }
            int index = index(items, id);
            if (index < 0 || items.getJSONObject(index).has("error")) {
                if (index < 0) items.put(action);
                else items.put(index, action);
                write("queue", new JSONObject().put("items", items));
            }
        }
        OfflineSync.wake(this);
        return new JSONObject().put("queued", true).put("request_id", id).put("month", month);
    }

    private static int index(JSONArray items, String id) {
        for (int i = 0; i < items.length(); i++)
            if (id.equals(items.optJSONObject(i).optString("id"))) return i;
        return -1;
    }

    // Network responses replace only their own entry. Enqueues can run while the server is busy.
    void replace(String id, JSONObject action) throws Exception {
        synchronized (LOCK) {
            JSONArray items = queue();
            int index = index(items, id);
            if (index < 0) return;
            if (action == null) items.remove(index);
            else items.put(index, action);
            write("queue", items.length() == 0 ? null : new JSONObject().put("items", items));
        }
    }
}
