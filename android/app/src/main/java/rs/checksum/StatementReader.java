package rs.checksum;

import android.content.Context;
import android.net.Uri;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

final class StatementReader {
    static JSONObject read(Context context, Uri uri) throws Exception {
        PDFBoxResourceLoader.init(context.getApplicationContext());
        ByteArrayOutputStream contents = new ByteArrayOutputStream();
        try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = stream.read(buffer)) != -1) {
                if (contents.size() + n > 10 * 1024 * 1024)
                    throw new FamilyApi.Failure("Выберите PDF до 10 МБ");
                contents.write(buffer, 0, n);
            }
        }
        // The import supports readable statements. No passwords are requested or stored.
        try (PDDocument doc = PDDocument.load(contents.toByteArray())) {
            if (doc.getNumberOfPages() > 100) throw new FamilyApi.Failure("Выберите выписку до 100 страниц");
            String text = new PDFTextStripper().getText(doc);
            JSONArray rows;
            try {
                rows = new JSONArray(FreedomStatement.parse(text));
            } catch (IllegalArgumentException e) {
                throw new FamilyApi.Failure(e.getMessage());
            }
            if (rows.length() == 0) throw new FamilyApi.Failure("В выписке нет покупок по карте");
            if (rows.length() > 500) throw new FamilyApi.Failure("Выберите период до 500 покупок");
            return new JSONObject().put("purchases", rows);
        } catch (NoClassDefFoundError e) {
            throw new FamilyApi.Failure("Выберите обычный PDF без шифрования и пароля");
        }
    }
}
