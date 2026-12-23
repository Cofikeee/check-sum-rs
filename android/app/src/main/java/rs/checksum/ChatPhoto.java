package rs.checksum;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.util.Base64;

import androidx.exifinterface.media.ExifInterface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Decode a bounded bitmap, correct camera orientation and strip location/EXIF data. */
final class ChatPhoto {
    final Bitmap thumbnail;
    final String jpeg, qr;

    private ChatPhoto(Bitmap thumbnail, String jpeg, String qr) {
        this.qr = qr;
        this.thumbnail = thumbnail;
        this.jpeg = jpeg;
    }

    static ChatPhoto restore(String jpeg, String qr) throws IOException {
        byte[] bytes = Base64.decode(jpeg, Base64.NO_WRAP);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 4;
        Bitmap thumb = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (thumb == null) throw new IOException();
        return new ChatPhoto(thumb, jpeg, qr != null && ReceiptQrDecoder.isReceipt(qr) ? qr : null);
    }

    static ChatPhoto read(ContentResolver resolver, Uri uri) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream in = resolver.openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, options);
        }
        int side = Math.max(options.outWidth, options.outHeight);
        if (side < 1 || side > 50000) throw new IOException();
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (side / options.inSampleSize > 3072) options.inSampleSize *= 2;
        int orientation;
        try (InputStream in = resolver.openInputStream(uri)) {
            orientation = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
        } catch (IOException ignored) {
            orientation = 1;
        }
        Bitmap bitmap;
        try (InputStream in = resolver.openInputStream(uri)) {
            bitmap = BitmapFactory.decodeStream(in, null, options);
        }
        if (bitmap == null) throw new IOException();
        // Decode before downscaling and re-encoding dense fiscal codes.
        String qr = new ReceiptQrDecoder().decode(bitmap);
        Matrix transform = new Matrix();
        float scale = Math.min(1f, 2048f / Math.max(bitmap.getWidth(), bitmap.getHeight()));
        transform.setScale(scale, scale);
        transform.postRotate(switch (orientation) {
            case 3, 4 -> 180;
            case 5, 6 -> 90;
            case 7, 8 -> -90;
            default -> 0;
        });
        if (orientation == 2 || orientation == 4 || orientation == 5 || orientation == 7)
            transform.postScale(-1, 1);
        Bitmap ready = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), transform, true);
        if (ready != bitmap) bitmap.recycle();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int quality : new int[]{88, 76, 62, 48}) {
            bytes.reset();
            if (!ready.compress(Bitmap.CompressFormat.JPEG, quality, bytes)) throw new IOException();
            if (bytes.size() <= 2_000_000) break;
        }
        if (bytes.size() > 2_000_000) throw new IOException();
        float ratio = Math.min(1f, 380f / Math.max(ready.getWidth(), ready.getHeight()));
        Bitmap thumb = Bitmap.createScaledBitmap(ready, Math.max(1, Math.round(ready.getWidth() * ratio)),
                Math.max(1, Math.round(ready.getHeight() * ratio)), true);
        if (ready != thumb) ready.recycle();
        return new ChatPhoto(thumb, Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP), qr);
    }
}
