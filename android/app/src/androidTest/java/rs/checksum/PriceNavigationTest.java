package rs.checksum;

import junit.framework.TestCase;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.YearMonth;

public final class PriceNavigationTest extends TestCase {
    public void testLinksSurviveCacheAndHiddenProductsStayHidden() throws Exception {
        JSONObject data = new JSONObject("{as_of:'2026-12-23',catalogue:[{key:'a',version:0,"
                + "name:'KINDER',shop:'Maxi',kind:null,hidden:true,unit:'kg',size:null,measured:false,"
                + "receipt_group:'a',history:[{date:'2026-02-01',price:null,pack_price:'120',total:'240',"
                + "manual:false,item_id:4,receipt_id:2}]}]}");
        PriceCatalogue catalogue = PriceCatalogue.read(new JSONObject(data.toString()));
        PriceLinks.Selection link = catalogue.links.find(new PriceLinks.Line(false, 2, 4));
        assertEquals("KINDER", link.item().name());
        assertEquals("120", link.point().packPrice().toPlainString());
        assertEquals(1, catalogue.links.count(link.item()));
        assertEquals("240", catalogue.links.receipts(link.item()).get(0).total().toPlainString());
        assertEquals(1, catalogue.find(true, "").hiddenCount());
        assertTrue(catalogue.find(true, "").unknown().isEmpty());
        assertNull(catalogue.links.find(new PriceLinks.Line(true, 2, 4)));
    }

    public void testOpenChecksMonthSourceAndLineAndHonoursOfflineDeletion() throws Exception {
        YearMonth month = YearMonth.of(2026, 12);
        JSONObject history = new JSONObject("{month:'2026-12',entries:["
                + "{manual:true,id:2,amount:'60',items:[{id:2}]},"
                + "{manual:false,id:2,amount:'250',items:[{id:4},{id:5}]}]}");
        PriceLinks.Line line = new PriceLinks.Line(false, 2, 5);
        assertEquals("250", PriceReceipts.find(month, history, null, new JSONArray(), line).getString("amount"));
        assertNull(PriceReceipts.find(month.minusMonths(1), history, null, new JSONArray(), line));
        assertNull(PriceReceipts.find(month, history, null, new JSONArray(), new PriceLinks.Line(false, 2, 2)));
        JSONArray queue = new JSONArray("[{id:'remove',path:'purchases/delete',body:{},original:{manual:false,id:2}}]");
        assertNull(PriceReceipts.find(month, history, null, queue, line));
    }
}
