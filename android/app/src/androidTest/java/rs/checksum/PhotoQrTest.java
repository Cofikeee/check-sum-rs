package rs.checksum;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import junit.framework.TestCase;

/** Synthetic QR modules, one bit per column, quiet zone included. No requests to the tax service. */
public final class PhotoQrTest extends TestCase {
    private static final long[] FIRST = {
            0x0000000000L, 0x0000000000L, 0x0000000000L, 0x0000000000L, 0x01fd8fc7f0L,
            0x01047e4410L, 0x01748af5d0L, 0x01756c95d0L, 0x0175f8f5d0L, 0x010420d410L,
            0x01fd5557f0L, 0x000194d000L, 0x007ca007d0L, 0x011c8e3a70L, 0x00022e0dc0L,
            0x00abdbf020L, 0x00617d2d50L, 0x0115f15340L, 0x0061399d50L, 0x009985f060L,
            0x0060f8edb0L, 0x015db78350L, 0x005b3efd10L, 0x009f9a3390L, 0x01df2ce5d0L,
            0x01f1105000L, 0x0075a9e7f0L, 0x0191dc5410L, 0x00df38b5d0L, 0x01e97455d0L,
            0x00fd9835d0L, 0x00ab5a4410L, 0x007475d7f0L, 0x0000000000L, 0x0000000000L,
            0x0000000000L, 0x0000000000L
    };
    private static final long[] SECOND = {
            0x0000000000L, 0x0000000000L, 0x0000000000L, 0x0000000000L, 0x01fd8ea7f0L,
            0x01047f8410L, 0x01748bd5d0L, 0x01756cb5d0L, 0x0175f935d0L, 0x0104201410L,
            0x01fd5557f0L, 0x000194f000L, 0x007ca1a7d0L, 0x011c8eb300L, 0x00022fd460L,
            0x00abdbd820L, 0x00617cdf80L, 0x0115f16b20L, 0x006128ad00L, 0x00998c3280L,
            0x0060f1dca0L, 0x015db72bb0L, 0x005b3e9590L, 0x009f9bf810L, 0x01df2ced90L,
            0x01f1119000L, 0x0075a907f0L, 0x0191d4b410L, 0x00df2055d0L, 0x01e97455d0L,
            0x00fd9b95d0L, 0x00ab5fe410L, 0x00747457f0L, 0x0000000000L, 0x0000000000L,
            0x0000000000L, 0x0000000000L
    };

    private void draw(Bitmap image, long[] rows, int offset) {
        Canvas canvas = new Canvas(image);
        Paint paint = new Paint();
        paint.setColor(Color.BLACK);
        for (int y = 0; y < rows.length; y++) {
            for (int x = 0; x < rows.length; x++) {
                if ((rows[y] & (1L << x)) != 0) {
                    canvas.drawRect(offset + x * 8, y * 8, offset + (x + 1) * 8, (y + 1) * 8, paint);
                }
            }
        }
    }

    public void testRecognizesOneFiscalCodeAndRejectsAmbiguousPhoto() {
        ReceiptQrDecoder decoder = new ReceiptQrDecoder();
        Bitmap photo = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888);
        photo.eraseColor(Color.WHITE);
        assertNull(decoder.decode(photo));
        draw(photo, FIRST, 0);
        assertEquals("https://suf.purs.gov.rs/v/?vl=test", decoder.decode(photo));
        draw(photo, SECOND, 320);
        assertNull(decoder.decode(photo));
    }
}
