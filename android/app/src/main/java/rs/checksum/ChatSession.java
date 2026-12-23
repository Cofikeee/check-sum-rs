package rs.checksum;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/** One purchase per conversation. Keep corrections through rotation, never store the transcript. */
public final class ChatSession extends ViewModel {
    record Turn(String text, boolean user, String cost) {}
    final ArrayList<Turn> turns = new ArrayList<>();
    final MutableLiveData<Boolean> changed = new MutableLiveData<>(true);
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    String context = "", pending = "", error = "", input = "";
    String photoId, warning;
    private OfflineStore store;
    private boolean restoring, cleared;
    private final ArrayList<Runnable> afterRestore = new ArrayList<>();
    private static final ExecutorService disk = Executors.newSingleThreadExecutor();
    ChatPhoto photo;
    JSONObject draft, saved;

    // One encrypted draft per login. Never automatically submit a paid request.
    void open(OfflineStore local) {
        if (store != null) return;
        store = local;
        restoring = true;
        pending = "Открываю чат…";
        disk.execute(() -> {
            try {
                JSONObject data = local.read("chat");
                ChatPhoto image = data == null || data.isNull("image") ? null
                        : ChatPhoto.restore(data.getString("image"), data.optString("qr", null));
                main.post(() -> {
                    if (data != null) {
                        input = data.optString("input");
                        context = data.optString("context");
                        photoId = data.optString("photo_id", null);
                        draft = data.optJSONObject("draft");
                        warning = data.optString("warning", null);
                        photo = image;
                        if (draft != null || !context.isEmpty())
                            turns.add(new Turn(data.optString("reply", "Черновик на телефоне"), false, ""));
                    }
                    restored();
                });
            } catch (Exception e) {
                main.post(() -> {
                    error = "Не удалось прочитать локальный черновик";
                    restored();
                });
            }
        });
    }

    private void restored() {
        restoring = false;
        pending = "";
        changed.setValue(true);
        for (Runnable action : afterRestore) action.run();
        afterRestore.clear();
    }

    void persist() {
        if (store == null || restoring || saved != null) return;
        HashMap<String, Object> state = new HashMap<>();
        if (draft != null || photo != null || !input.trim().isEmpty() || !context.isEmpty()) {
            state.put("input", input);
            state.put("context", context);
            if (photo != null) {
                state.put("image", photo.jpeg);
                if (photo.qr != null) state.put("qr", photo.qr);
            }
            if (draft != null) state.put("draft", draft);
            if (photoId != null) state.put("photo_id", photoId);
            if (warning != null) state.put("warning", warning);
            if (!turns.isEmpty()) state.put("reply", turns.get(turns.size() - 1).text());
        }
        disk.execute(() -> writeDraft(state.isEmpty() ? null : new JSONObject(state)));
    }

    private void writeDraft(JSONObject data) {
        try {
            store.write("chat", data);
        } catch (Exception e) {
            main.post(() -> {
                if (cleared || saved != null) return;
                error = "Не удалось сохранить черновик на телефоне";
                changed.setValue(true);
            });
        }
    }

    private <T> void run(String status, Callable<T> task, Consumer<T> success) {
        if (!pending.isEmpty()) return;
        error = "";
        pending = status;
        changed.setValue(true);
        executor.execute(() -> {
            try {
                T result = task.call();
                main.post(() -> {
                    pending = "";
                    success.accept(result);
                    if (saved != null) disk.execute(() -> writeDraft(null));
                    else persist();
                    changed.setValue(true);
                });
            } catch (Exception e) {
                main.post(() -> {
                    pending = "";
                    error = e instanceof FamilyApi.Failure ? e.getMessage()
                            : e instanceof PhotoError ? "Не удалось открыть фото. Выбери другой снимок."
                            : "Нет ответа сервера. Проверь интернет и повтори попытку.";
                    changed.setValue(true);
                });
            }
        });
    }

    private static final class PhotoError extends Exception {}

    void attach(ContentResolver resolver, Uri uri, File temporary) {
        if (restoring) {
            afterRestore.add(() -> attach(resolver, uri, temporary));
            return;
        }
        run("Готовлю фото…", () -> {
            try {
                return ChatPhoto.read(resolver, uri);
            } catch (Exception e) {
                throw new PhotoError();
            } finally {
                if (temporary != null) temporary.delete();
            }
        }, value -> photo = value);
    }

    void send(FamilyApi api) {
        String message = input.trim();
        boolean image = photo != null;
        if (!image && message.isEmpty()) return;
        persist();
        if (!OfflineSync.online(store.context)) {
            error = "Для GPT нужен интернет. Черновик останется на телефоне. Отправь его, когда появится сеть.";
            changed.setValue(true);
            return;
        }
        HashMap<String, String> fields = new HashMap<>();
        fields.put("text", message);
        fields.put("context", context);
        if (image) fields.put("photo", photo.jpeg);
        else if (photoId != null) fields.put("photo_id", photoId);
        run(image ? "Читаю чек…" : "Разбираю покупку…", () ->
                api.request("chat/message", new JSONObject(fields)), result -> {
            String user = (image ? "Фото чека" + (message.isEmpty() ? "" : "\n") : "") + message;
            turns.add(new Turn(user, true, ""));
            String reply = result.optString("reply");
            turns.add(new Turn(reply, false, result.isNull("usd") ? "" : UsageDialog.usd(result.optString("usd"))));
            draft = result.optJSONObject("draft");
            warning = result.optString("warning", null);
            photoId = result.isNull("photo_id") ? null : result.optString("photo_id");
            String next = draft == null ? context + "\nПользователь: " + user + "\nПомощник: " + reply
                    : "Последний черновик: " + draft;
            context = result.optBoolean("duplicate") ? "" : next.substring(Math.max(0, next.length() - 24000));
            input = "";
            photo = null;
        });
    }

    void saveQr() {
        if (photo == null || photo.qr == null) return;
        String url = photo.qr;
        run("Сохраняю чек…", () -> store.enqueue("scan", new JSONObject().put("url", url)), result -> saved = result);
    }

    void save() {
        if (draft == null) return;
        JSONObject purchase = draft;
        run("Сохраняю…", () -> store.enqueue("chat/purchases", purchase), result -> saved = result);
    }

    @Override protected void onCleared() {
        cleared = true;
        executor.shutdown();
    }
}
