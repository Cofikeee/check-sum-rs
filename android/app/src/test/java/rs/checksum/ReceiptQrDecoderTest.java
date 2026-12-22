package rs.checksum;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ReceiptQrDecoderTest {
    @Test public void acceptsTaxCoreReceiptVariants() {
        assertTrue(ReceiptQrDecoder.isReceipt("https://suf.purs.gov.rs/v/?vl=abc%2B123%3D"));
        assertTrue(ReceiptQrDecoder.isReceipt("https://tap.suf.purs.gov.rs/v?a=1&vl=abc"));
    }

    @Test public void ignoresSecondaryCodesAndUntrustedLinks() {
        for (String qr : new String[]{"12345", "Loyalty program", "https://example.org/?vl=xyz",
                "http://suf.purs.gov.rs/v/?vl=abc", "https://suf.purs.gov.rs.other.net/v/?vl=abc",
                "https://suf.purs.gov.rs/v/?vl=", "https://suf.purs.gov.rs/v/?code=1",
                "https://suf.purs.gov.rs:8888/v/?vl=abc", "https://suf.purs.gov.rs/shop?vl=abc"}) {
            assertFalse(qr, ReceiptQrDecoder.isReceipt(qr));
        }
    }
}
