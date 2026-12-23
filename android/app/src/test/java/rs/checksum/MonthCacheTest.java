package rs.checksum;

import org.junit.Test;

import java.time.YearMonth;

import static org.junit.Assert.*;

public class MonthCacheTest {
    private final YearMonth december = YearMonth.of(2026, 12);
    private final YearMonth january = december.plusMonths(1);
    private final MonthCache<String> cache = new MonthCache<>();

    @Test public void swipingAcrossYearReusesPreloadAndKeepsEmptyMonth() {
        MonthCache.Ticket preload = cache.begin(january);
        cache.centerOn(january);
        assertNull(cache.begin(january));
        assertTrue(cache.finish(january, preload));
        cache.put(january, "empty", 10);
        cache.centerOn(december);
        assertTrue(cache.fresh(january, 30_009));
        assertFalse(cache.fresh(january, 30_010));
        assertEquals("empty", cache.get(january));
    }

    @Test public void oldResponseCannotReplaceExplicitRefreshOrNewRequest() {
        MonthCache.Ticket first = cache.begin(december);
        cache.put(december, "fresh", 15);
        assertFalse(cache.finish(december, first));
        MonthCache.Ticket second = cache.begin(december);
        cache.invalidate();
        MonthCache.Ticket third = cache.begin(december);
        assertFalse(cache.finish(december, second));
        assertTrue(cache.finish(december, third));
        assertEquals("fresh", cache.get(december));
        assertFalse(cache.fresh(december, 16));
    }

    @Test public void diskReadStartedBeforeAnOfflineEditCannotReplaceTheNewProjection() {
        MonthCache.Ticket first = cache.begin(december);
        MonthCache.Ticket second = cache.begin(december, true);
        assertTrue(first.cancelled);
        assertFalse(cache.finish(december, first));
        assertTrue(cache.finish(december, second));
    }

    @Test public void jumpDropsDistantDataAndLogoutDiscardsAllHistory() {
        cache.put(december, "old", 1);
        MonthCache.Ticket old = cache.begin(january);
        cache.centerOn(december.plusMonths(4));
        assertTrue(old.cancelled);
        assertNull(cache.get(december));
        assertFalse(cache.finish(january, old));
        cache.put(january, "new", 2);
        MonthCache.Ticket pending = cache.begin(december);
        cache.clear();
        assertNull(cache.get(january));
        assertFalse(cache.finish(december, pending));
    }
}
