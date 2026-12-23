package rs.checksum;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Set;

final class SyncPolicy {
    static boolean needsCorrection(int status) {
        return status >= 400 && status < 500 && status != 408 && status != 425 && status != 429;
    }

    // On a new family revision, update the viewed month first, then the newest remaining ones.
    static Set<YearMonth> pending(YearMonth viewed, Collection<YearMonth> available,
                                  Collection<YearMonth> unfinished, boolean changed, boolean force) {
        Set<YearMonth> pending = new LinkedHashSet<>();
        Collection<YearMonth> needed = changed ? available : unfinished;
        if (force || needed.contains(viewed)) pending.add(viewed);
        needed.stream().sorted(Comparator.reverseOrder()).forEach(pending::add);
        return pending;
    }

    static BigDecimal adjusted(BigDecimal total, String oldAmount, String amount) {
        BigDecimal previous = oldAmount.isEmpty() ? BigDecimal.ZERO : new BigDecimal(oldAmount);
        return total.add(new BigDecimal(amount)).subtract(previous);
    }
}
