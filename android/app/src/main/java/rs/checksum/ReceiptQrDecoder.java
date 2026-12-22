package rs.checksum;

import androidx.camera.core.ImageProxy;

import java.net.URI;
import java.util.Collections;
import java.util.Locale;

import zxingcpp.BarcodeReader;

/** One reader per analyzer thread. No camera frames leave the device. */
final class ReceiptQrDecoder {
    private final BarcodeReader reader = new BarcodeReader();

    ReceiptQrDecoder() {
        reader.getOptions().setFormats(Collections.singleton(BarcodeReader.Format.QR_CODE));
        reader.getOptions().setTryHarder(true);
        reader.getOptions().setMaxNumberOfSymbols(4);
    }

    String decode(ImageProxy image) {
        // Read the full resolution Y plane, including the quiet zone outside the guide.
        for (var result : reader.read(image)) {
            String text = result.getText();
            if (text != null && isReceipt(text.trim())) return text.trim();
        }
        return null;
    }

    static boolean isReceipt(String value) {
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getFragment() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!host.equals("suf.purs.gov.rs") && !host.endsWith(".suf.purs.gov.rs")) return false;
            if (!("/v/".equals(uri.getPath()) || "/v".equals(uri.getPath()))
                    || uri.getRawQuery() == null) return false;
            for (String part : uri.getRawQuery().split("&")) {
                if (part.startsWith("vl=") && part.length() > 3) return true;
            }
        } catch (IllegalArgumentException ignored) {
            // A QR code can also contain arbitrary text.
        }
        return false;
    }
}
