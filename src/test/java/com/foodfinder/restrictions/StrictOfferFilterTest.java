package com.foodfinder.restrictions;

import com.foodfinder.personal.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StrictOfferFilterTest {
    StrictOfferFilter filter=new StrictOfferFilter();
    Preferences none=Preferences.defaults();
    OfferEvidence evidence(OfferEvidence.Claim... claims) {
        return new OfferEvidence(List.of(),"partial","staff","test fixture",Instant.EPOCH,List.of(claims));
    }
    OfferEvidence.Claim claim(String kind,String code,String status) { return new OfferEvidence.Claim(kind,code,status); }
    @Test void unrestrictedUnknownIsEligible() {
        assertTrue(filter.evaluate(OfferEvidence.unknown(),none,none,null).eligible());
    }
    @Test void allSelectedDietsRequirePositiveEvidence() {
        for(String diet:List.of("vegan","vegetarian","pescatarian","no_red_meat")) {
            Preferences p=Preferences.parse(Map.of("diet",diet));
            assertFalse(filter.evaluate(OfferEvidence.unknown(),p,none,"show_unverified").eligible());
            assertFalse(filter.evaluate(evidence(claim("diet",diet,"absent")),p,none,null).eligible());
            assertTrue(filter.evaluate(evidence(claim("diet",diet,"present")),p,none,null).eligible());
        }
    }
    @Test void allergensPresentNeverRelaxedAndUnknownRequiresExplicitRequest() {
        Preferences p=Preferences.parse(Map.of("avoided_allergens",List.of("lactate"),"allergen_policy","show_unverified"));
        assertFalse(filter.evaluate(OfferEvidence.unknown(),p,none,null).eligible());
        var decision=filter.evaluate(OfferEvidence.unknown(),p,none,"show_unverified");
        assertTrue(decision.eligible());assertEquals(List.of("lactate"),decision.unverifiedAllergens());
        assertFalse(filter.evaluate(evidence(claim("allergen","lactate","present")),p,none,"show_unverified").eligible());
        assertTrue(filter.evaluate(evidence(claim("allergen","lactate","absent")),p,none,null).eligible());
    }
    @Test void unrelatedAllergensDoNotExcludeAndGlutenIsIndependent() {
        Preferences p=Preferences.parse(Map.of("diet","pescatarian","gluten_free",true));
        var evidence=evidence(claim("diet","pescatarian","present"),claim("allergen","gluten","absent"),claim("allergen","peste","present"));
        assertTrue(filter.evaluate(evidence,p,none,null).eligible());
        assertFalse(filter.evaluate(evidence(claim("diet","pescatarian","present")),p,none,null).eligible());
    }
    @Test void ingredientAbsenceMustBeDeclaredEvenWithCompleteRecipe() {
        Preferences p=Preferences.parse(Map.of("avoided_ingredients",List.of(" Ceapa ")));
        assertFalse(filter.evaluate(OfferEvidence.unknown(),p,none,"show_unverified").eligible());
        assertTrue(filter.evaluate(evidence(claim("ingredient","ceapa","absent")),p,none,null).eligible());
        assertFalse(filter.evaluate(evidence(claim("ingredient","ceapa","present")),p,none,null).eligible());
        assertFalse(filter.evaluate(new OfferEvidence(List.of("pui"),"complete","menu","fixture",Instant.EPOCH,List.of()),p,none,null).eligible());
    }
    @Test void explicitFiltersCannotClearProfileAndAdditionalRestrictionsIntersect() {
        Preferences p=Preferences.parse(Map.of("diet","vegan"));
        Preferences explicit=Preferences.parse(Map.of("gluten_free",true));
        assertFalse(filter.evaluate(OfferEvidence.unknown(),p,none,null).eligible());
        assertFalse(filter.evaluate(evidence(claim("diet","vegan","present")),p,explicit,null).eligible());
        assertThrows(IllegalArgumentException.class,()->filter.evaluate(OfferEvidence.unknown(),p,none,"relax_all"));
    }
}
