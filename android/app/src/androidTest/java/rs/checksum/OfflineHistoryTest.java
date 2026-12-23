package rs.checksum;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.YearMonth;

import junit.framework.TestCase;

/** Uses the platform's real org.json implementation. No network, preferences or user data. */
public final class OfflineHistoryTest extends TestCase {
    private static final YearMonth DEC = YearMonth.of(2026, 12);
    private static final String ID = "11feeccd-b19e-46cb-b976-e05fc2537644";

    private JSONObject history() throws Exception {
        return new JSONObject("{month:'2026-12', member:'Тест', total:'95', entries:[{id:5, manual:false,"
                + "version:2, shop:'Кафе', amount:'95', purchased:'2026-12-05T14:00:00',"
                + "items:[{id:6, name:'Чай', amount:'100', quantity:'2'}]}]}");
    }

    private JSONObject sync() throws Exception {
        return new JSONObject("{months:['2026-12'],categories:[{id:'FOOD/TEA',category_wide:'Напитки',"
                + "category_narrow:'Чай'}]}");
    }

    private JSONObject action(String path, JSONObject body) throws Exception {
        return new JSONObject().put("path", path).put("body", body).put("id", ID)
                .put("month", DEC.toString()).put("created", "2026-12-10T09:01:00");
    }

    private JSONObject project(JSONObject original, JSONObject action) throws Exception {
        return OfflineHistory.project(DEC, original, sync(), new JSONArray().put(action));
    }

    public void testOfflineManualUsesPurchaseDateAndDeduplicatesLostResponse() throws Exception {
        JSONObject manual = action("manual", new JSONObject("{text:'Киоск | Вода | l | 2', amount:'25.02',"
                + "purchased:'2026-12-09'}").put("request_id", ID));
        JSONObject data = project(history(), manual);
        assertEquals("120.02", data.getString("total"));
        JSONObject first = data.getJSONArray("entries").getJSONObject(0);
        assertEquals("2026-12-09", first.getString("purchased"));
        assertEquals("Вода", first.getJSONArray("items").getJSONObject(0).getString("name"));
        JSONObject downloaded = history();
        downloaded.getJSONArray("entries").getJSONObject(0).put("request_id", ID);
        assertEquals(1, project(downloaded, manual).getJSONArray("entries").length());
    }

    public void testEditMovesAcrossMonthsAndPreservesDiscountAndCategory() throws Exception {
        JSONObject body = new JSONObject("{date:'2027-01-03',shop:'Новый магазин',"
                + "items:[{id:6,name:'Зелёный чай',category:'FOOD/TEA',amount:'90'}]}");
        JSONObject edit = action("purchases/edit", body).put("month", "2027-01")
                .put("original", history().getJSONArray("entries").getJSONObject(0));
        assertEquals("0", project(history(), edit).getString("total"));
        JSONObject january = OfflineHistory.project(DEC.plusMonths(1), null, sync(), new JSONArray().put(edit));
        assertEquals("85", january.getString("total"));
        JSONObject purchase = january.getJSONArray("entries").getJSONObject(0);
        assertEquals("2027-01-03T14:00:00", purchase.getString("purchased"));
        JSONObject item = purchase.getJSONArray("items").getJSONObject(0);
        assertEquals("Чай", item.getString("category_narrow"));
        assertEquals("45.00", item.getString("price"));
        body.put("amount", "87");
        assertEquals("87", OfflineHistory.project(DEC.plusMonths(1), null, sync(), new JSONArray().put(edit))
                .getString("total"));
    }

    public void testDeleteConflictRestoresLatestSnapshot() throws Exception {
        JSONObject deletion = action("purchases/delete", new JSONObject())
                .put("original", history().getJSONArray("entries").getJSONObject(0));
        assertEquals(0, project(history(), deletion).getJSONArray("entries").length());
        deletion.put("error", "Покупка изменилась").put("status", 409);
        assertEquals("95", project(history(), deletion).getString("total"));
    }

    public void testUnknownQrAndForeignCurrencyDoNotInflateRsdTotal() throws Exception {
        JSONObject scan = action("scan", new JSONObject());
        JSONObject projected = project(history(), scan);
        assertEquals(2, projected.getJSONArray("entries").length());
        assertTrue(projected.getJSONArray("entries").getJSONObject(1).isNull("purchased"));
        assertEquals("95", projected.getString("total"));
        JSONObject chat = action("chat/purchases", new JSONObject("{merchant:'Кафе',"
                + "purchased:'2026-12-10',amount:'12',currency:'EUR',items:[{name:'Обед',amount:'12'}]}"));
        projected = project(history(), chat);
        assertEquals("95", projected.getString("total"));
        JSONObject row = projected.getJSONArray("entries").getJSONObject(0);
        assertEquals("2026-12-10", row.getString("purchased"));
        assertTrue(row.getString("offline_status").contains("12 EUR"));
        assertFalse(row.getJSONArray("items").getJSONObject(0).has("amount"));
        chat.getJSONObject("body").put("clock", "16:46:13");
        assertEquals("2026-12-10T16:46:13", project(history(), chat).getJSONArray("entries")
                .getJSONObject(0).getString("purchased"));
    }

    public void testStatementDuplicateRowsCountOnceAndOnlyInTheirMonth() throws Exception {
        JSONObject purchase = new JSONObject("{merchant:'Магазин',purchased:'2026-12-16',"
                + "amount:'74',currency:'RSD'}").put("request_id", ID);
        JSONObject january = new JSONObject(purchase.toString()).put("purchased", "2027-01-01")
                .put("request_id", "1ec0ac13-ec2d-4a27-901f-25012fc77a28");
        JSONArray purchases = new JSONArray().put(january).put(purchase).put(purchase);
        JSONObject statement = action("statement", new JSONObject().put("purchases", purchases));
        JSONObject december = project(history(), statement);
        assertEquals("169", december.getString("total"));
        assertEquals(2, december.getJSONArray("entries").length());
        assertEquals("2026-12-16", december.getJSONArray("entries").getJSONObject(0).getString("purchased"));
        assertEquals("74", OfflineHistory.project(DEC.plusMonths(1), null, sync(), new JSONArray().put(statement))
                .getString("total"));
    }

    public void testMissingDownloadIsDifferentFromEmptyMonth() throws Exception {
        assertNull(OfflineHistory.project(DEC, null, sync(), new JSONArray()));
        assertEquals("0", OfflineHistory.project(DEC.plusMonths(1), null, sync(), new JSONArray()).getString("total"));
    }
}
