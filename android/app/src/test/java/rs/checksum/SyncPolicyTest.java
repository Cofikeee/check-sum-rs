package rs.checksum;

import org.junit.Test;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class SyncPolicyTest {
    private final YearMonth dec = YearMonth.of(2026, 12), jan = dec.plusMonths(1), feb = jan.plusMonths(1);
    private final List<YearMonth> all = List.of(jan, dec, feb);

    @Test public void newFamilyRevisionUpdatesSelectedMonthBeforeEntireArchive() {
        assertEquals(List.of(jan, feb, dec),
                new ArrayList<>(SyncPolicy.pending(jan, all, List.of(dec), true, false)));
    }

    @Test public void interruptedDownloadResumesWhereItStoppedEvenWithoutANewRevision() {
        assertEquals(List.of(dec), new ArrayList<>(SyncPolicy.pending(jan, all, List.of(dec), false, false)));
        assertTrue(SyncPolicy.pending(jan, all, List.of(), false, false).isEmpty());
        assertEquals(List.of(jan), new ArrayList<>(SyncPolicy.pending(jan, all, List.of(), false, true)));
    }

    @Test public void removedMonthsAreNotRedownloadedOrShownAsStalePurchases() {
        assertEquals(List.of(feb), new ArrayList<>(SyncPolicy.pending(jan, List.of(feb), all, true, false)));
        assertTrue(SyncPolicy.pending(dec, List.of(), all, true, false).isEmpty());
    }

    @Test public void serverAndNetworkFailuresRetryButAStaleEditNeedsReview() {
        for (int status : new int[]{0, 200, 408, 425, 429, 500, 503, 504})
            assertFalse(SyncPolicy.needsCorrection(status));
        for (int status : new int[]{400, 401, 403, 404, 409, 413, 422})
            assertTrue(SyncPolicy.needsCorrection(status));
    }

    @Test public void changingLinesPreservesDiscountAndUsesExactCents() {
        BigDecimal amount = SyncPolicy.adjusted(new BigDecimal("19.99"), "10.00", "9.95");
        assertEquals(new BigDecimal("19.94"), amount);
        assertEquals(new BigDecimal("20.01"), SyncPolicy.adjusted(amount, "", "0.07"));
    }
}
