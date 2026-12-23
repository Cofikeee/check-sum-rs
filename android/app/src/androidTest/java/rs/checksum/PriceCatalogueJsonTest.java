package rs.checksum;

import junit.framework.TestCase;

import org.json.JSONObject;

/** Exercise Android's handling of nullable catalogue fields, without a network or a login. */
public final class PriceCatalogueJsonTest extends TestCase {
    public void testMeasuredItemNeverSendsSizeOrUnit() throws Exception {
        JSONObject data = new JSONObject("{as_of:'2026-12-22',catalogue:[{key:'shop/opaque',version:7,"
                + "name:'PARADAJZ',shop:'Maxi',kind:'Помидоры',brand:null,variant:null,group:'Овощи',"
                + "unit:'kg',size:'1',measured:true,history:[{date:'2026-12-22',price:'90.00',pack_price:null}]}]}");
        PriceCatalogue catalogue = PriceCatalogue.read(data);
        PriceCatalogue.Item item = catalogue.find(false, "овощи").groups().get(0).items.get(0);
        assertEquals("", item.brand());
        assertNull(item.last().packPrice());
        assertEquals("кг", item.priceUnit());
        JSONObject body = PriceEditor.body(item, PriceEditor.changes(item, "Помидоры", "", "Черри", "", "l", "3"));
        JSONObject edit = body.getJSONArray("edits").getJSONObject(0);
        assertEquals("shop/opaque", edit.getString("key"));
        assertEquals(7, edit.getLong("version"));
        assertEquals("Черри", edit.getString("variant"));
        assertTrue(edit.has("group") && edit.isNull("group"));
        assertFalse(edit.has("kind") || edit.has("unit") || edit.has("size"));
    }

    public void testUnknownPackIsEditableAndDoesNotEnterRanking() throws Exception {
        JSONObject data = new JSONObject("{as_of:'2026-12-22',catalogue:[{key:'key',version:0,"
                + "name:'MLEKO',shop:'Lidl',kind:null,brand:null,variant:null,group:null,"
                + "unit:null,size:null,measured:false,history:[{date:'2026-12-02',price:null,pack_price:'90'}]}]}");
        PriceCatalogue.Results results = PriceCatalogue.read(data).find(false, "млеко");
        assertTrue(results.groups().isEmpty());
        PriceCatalogue.Item item = results.unknown().get(0);
        JSONObject edit = PriceEditor.body(item, PriceEditor.changes(item, "Молоко", "Pilos", "", "", "l", "0,9"))
                .getJSONArray("edits").getJSONObject(0);
        assertEquals("0.9", edit.getString("size"));
        assertEquals("l", edit.getString("unit"));
        assertEquals("Молоко", edit.getString("kind"));
        assertEquals("Pilos", edit.getString("brand"));
        assertFalse(edit.has("variant") || edit.has("group"));
    }

    public void testGramPricesUseTheSameUnitForRankingAndDisplay() throws Exception {
        JSONObject data = new JSONObject("{as_of:'2026-12-22',catalogue:[{key:'chocolate',version:1,"
                + "name:'KINDER CHOCOLATE 150G',shop:'Maxi',kind:'Kinder Chocolate',brand:'Kinder',"
                + "unit:'kg',size:'0.15',measured:false,history:[{date:'2026-12-20',"
                + "price:'1800.00',price_100g:'180.00',pack_price:'270'}]}]}");
        PriceCatalogue.Results results = PriceCatalogue.read(data).find(false, "киндер");
        assertTrue(results.unknown().isEmpty());
        PriceCatalogue.Item item = results.groups().get(0).items.get(0);
        assertEquals("kg", item.unit());
        assertEquals("100 г", item.priceUnit());
        assertEquals("180.00", item.last().price().toPlainString());
        assertEquals("270", item.last().packPrice().toPlainString());
    }

    public void testMissingSaleUnitIsNotDisplayedAsPieces() throws Exception {
        JSONObject data = new JSONObject("{as_of:'2026-12-22',catalogue:[{key:'garlic',version:1,"
                + "name:'LUK BELI',shop:'Shop',kind:'Чеснок',unit:'kg',size:null,measured:false,weight_option:true,"
                + "last_purchase:{quantity:'0.138',unit:null,unit_price:'499.99',total:'69.00',category:'Овощи'},"
                + "history:[{date:'2026-12-22',price:null,pack_price:'500'}]}]}");
        PriceCatalogue.Item garlic = PriceCatalogue.read(data).find(false, "овощи").unknown().get(0);
        assertTrue(garlic.weightOption());
        assertEquals("", garlic.sale().unit());
        assertTrue(garlic.sale().line().contains("0,138 ×"));
        assertFalse(garlic.comparable());
    }

    public void testHiddenProductUsesLatestPurchaseEvenWhenImportedLater() throws Exception {
        JSONObject data = new JSONObject("{as_of:'2026-12-22',catalogue:[{key:'key',version:0,"
                + "name:'MLEKO',shop:'Lidl',kind:null,brand:null,variant:null,group:null,hidden:true,"
                + "hidden_at:'2026-12-22T10:30:25.123456+01:00',"
                + "added_at:'2026-12-21T18:05:06.123456+01:00',unit:null,size:null,measured:false,"
                + "history:[{date:'2026-12-02',price:null,pack_price:'90'},"
                + "{date:'2026-12-12',price:null,pack_price:'105'}]}]}");
        PriceCatalogue catalogue = PriceCatalogue.read(new JSONObject(data.toString()));
        assertEquals(1, catalogue.find(false, "").hiddenCount());
        assertTrue(catalogue.find(false, "").unknown().isEmpty());
        var item = catalogue.review(null, false, "Lidl", true, PriceCatalogue.Order.NEWEST_FIRST).get(0);
        assertEquals("2026-12-22T10:30:25.123456+01:00", catalogue.hiddenAt(item).toString());
        assertEquals("2026-12-12", item.last().date().toString());
        data.getJSONArray("catalogue").put(new JSONObject("{key:'other',version:0,name:'CAJ',shop:'Lidl',"
                + "hidden:true,measured:false,added_at:'2026-12-22T11:00:00+01:00',"
                + "history:[{date:'2026-12-08',price:null,pack_price:'90'}]}"));
        PriceCatalogue cached = PriceCatalogue.read(data);
        assertEquals("MLEKO", cached.review(null, true, "", true, PriceCatalogue.Order.NEWEST_FIRST).get(0).name());
        assertEquals("CAJ", cached.review(null, true, "", true, PriceCatalogue.Order.OLDEST_FIRST).get(0).name());
    }
}
