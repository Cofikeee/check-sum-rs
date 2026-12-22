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
    String photoId;
    ChatPhoto photo;
    JSONObject draft, saved;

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
            photoId = result.isNull("photo_id") ? null : result.optString("photo_id");
            String next = draft == null ? context + "\nПользователь: " + user + "\nПомощник: " + reply
                    : "Последний черновик: " + draft;
            context = next.substring(Math.max(0, next.length() - 24000));
            input = "";
            photo = null;
        });
    }

    void save(FamilyApi api) {
        if (draft == null) return;
        JSONObject purchase = draft;
        run("Сохраняю…", () -> api.request("chat/purchases", purchase), result -> saved = result);
    }

    @Override protected void onCleared() {
        executor.shutdownNow();
    }
}
