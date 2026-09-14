package com.foodfinder.mvp;

import com.foodfinder.IntegrationTest;
import com.foodfinder.catalogv1.CatalogController;
import com.foodfinder.discovery.*;
import com.foodfinder.personal.*;
import com.foodfinder.restrictions.StrictOfferFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@IntegrationTest @AutoConfigureMockMvc
class PocSelectionTest extends MvpFixtures {
    @Autowired CatalogController catalog;
    @Autowired Geography geography;
    @Autowired StrictOfferFilter strict;
    @Autowired PersonalRanking ranking;

    @Test void selectionKeepsBudgetRestrictionsAndExhaustionWithoutCatalogFallback() {
        long chosen=offer("Selected meal","30.00");
        offer("Unselected drink","5.00");
        var service=new DiscoveryService(catalog,geography,strict,evidence,ranking,3,"of_"+chosen);
        var body=new HashMap<String,Object>();body.put("context",Map.of());
        var found=service.query(body,Preferences.defaults(),false,true,null);
        assertEquals(1,found.get("total"));
        body.put("exclude_offer_ids",List.of("of_"+chosen));
        assertEquals("exhausted",service.query(body,Preferences.defaults(),false,true,null).get("state"));
        body.remove("exclude_offer_ids");body.put("context",Map.of("budget_lei","20.00"));
        assertEquals("empty",service.query(body,Preferences.defaults(),false,true,null).get("state"));
        body.put("context",Map.of());
        var restricted=Preferences.parse(Map.of("avoided_allergens",List.of("gluten")));
        assertEquals("empty",service.query(body,restricted,true,true,null).get("state"));
        assertEquals(1,service.query(body,Preferences.defaults(),false,false,null).get("total"));
        var missing=new DiscoveryService(catalog,geography,strict,evidence,ranking,3,"of_999999999");
        assertEquals("empty",missing.query(body,Preferences.defaults(),false,true,null).get("state"));
    }
}
