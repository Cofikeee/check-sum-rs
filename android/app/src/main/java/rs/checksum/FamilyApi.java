package rs.checksum;

import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;

final class FamilyApi {
    private static final String ALIAS = "family-access";
    final String server;
    private final String token;
    private String session;

    FamilyApi(String server, String token) {
        this.server = server.trim().replaceAll("/+$", "");
        this.token = token.trim();
        URI uri = URI.create(this.server);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !this.token.matches("[a-zA-Z0-9_-]{32,128}")) {
            throw new IllegalArgumentException();
        }
    }

    static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance("AES", "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    void save(SharedPreferences prefs) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        cipher.updateAAD(server.getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
        session = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
        prefs.edit().putString("server", server)
                .putString("iv", session)
                .putString("token", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply();
    }

    static FamilyApi load(SharedPreferences prefs) throws Exception {
        if (!prefs.contains("server")) return null;
        String server = prefs.getString("server", "");
        String session = prefs.getString("iv", "");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(session, Base64.NO_WRAP)));
        cipher.updateAAD(server.getBytes(StandardCharsets.UTF_8));
        byte[] decoded = cipher.doFinal(Base64.decode(prefs.getString("token", ""), Base64.NO_WRAP));
        FamilyApi client = new FamilyApi(server, new String(decoded, StandardCharsets.UTF_8));
        client.session = session;
        return client;
    }

    // The random IV changes on every login, even with the same server and token.
    String session() { return session; }

    boolean active(SharedPreferences prefs) {
        return session != null && session.equals(prefs.getString("iv", null))
                && server.equals(prefs.getString("server", null));
    }

    static class Failure extends Exception {
        final int status;
        Failure(String message) { this(0, message); }
        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    HttpsURLConnection connection(String path) throws Exception {
        HttpsURLConnection http = (HttpsURLConnection) new URL(server + "/v1/" + path).openConnection();
        http.setInstanceFollowRedirects(false);
        http.setConnectTimeout(10000);
        http.setReadTimeout(45000);
        http.setUseCaches(false);
        http.setRequestProperty("Authorization", "Bearer " + token);
        return http;
    }

    void backup(OutputStream destination) throws Exception {
        HttpsURLConnection http = connection("backup");
        try {
            http.setReadTimeout(150000);
            http.setRequestProperty("Accept-Encoding", "identity");
            if (http.getResponseCode() != 200)
                throw new Failure("Сервер не смог создать копию. Попробуй позже");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = http.getInputStream()) {
                byte[] buffer = new byte[32768];
                long count = 0;
                int n;
                while ((n = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, n);
                    destination.write(buffer, 0, n);
                    count += n;
                }
                StringBuilder hex = new StringBuilder();
                for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
                if (count < 5 || !hex.toString().equals(http.getHeaderField("X-Backup-SHA256")))
                    throw new Failure("Копия не прошла проверку целостности");
            }
        } finally {
            http.disconnect();
        }
    }

    JSONObject request(String path, JSONObject body) throws Exception {
        HttpsURLConnection http = connection(path);
        try {
            if ("statement".equals(path) || "chat/message".equals(path)) http.setReadTimeout(150000);
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                http.setFixedLengthStreamingMode(bytes.length);
                http.setDoOutput(true);
                http.setRequestMethod("POST");
                http.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = http.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = http.getResponseCode();
            if (status == 413) throw new Failure(status, switch (path) {
                case "statement" -> "Выписка слишком большая. Выбери период покороче.";
                case "chat/message" -> "Сообщение слишком большое. Уменьши фото или сократи текст.";
                default -> "Слишком много данных для отправки.";
            });
            InputStream stream = status == 200 ? http.getInputStream() : http.getErrorStream();
            if (stream == null) throw new Failure(status, "Сервер вернул ошибку " + status);
            StringBuilder data = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) data.append(line);
            }
            JSONObject json;
            try {
                json = new JSONObject(data.toString());
            } catch (org.json.JSONException invalid) {
                throw new Failure(status, "Сервер вернул ошибку " + status);
            }
            if (status != 200) {
                Object detail = json.opt("detail");
                throw new Failure(status, detail instanceof String ? (String) detail : "Проверь введённые данные");
            }
            return json;
        } finally {
            http.disconnect();
        }
    }
}
