package rs.checksum;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class UsageDialogTest {
    @Test public void keepsSubCentCostsVisible() {
        assertEquals("$0.00243", UsageDialog.usd("0.0024330000"));
        assertEquals("$0.00129", UsageDialog.usd("0.00129375"));
        assertEquals("< $0.00001", UsageDialog.usd("0.00000075"));
        assertEquals("$0.00000", UsageDialog.usd("0"));
    }
}
