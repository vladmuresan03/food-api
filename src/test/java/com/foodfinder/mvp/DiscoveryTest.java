package com.foodfinder.mvp;

import com.foodfinder.IntegrationTest;
import com.foodfinder.restrictions.OfferEvidence;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@IntegrationTest @AutoConfigureMockMvc
@TestPropertySource(properties="foodfinder.personal.allowed-origins=https://food.treloc.com")
class DiscoveryTest extends MvpFixtures {
    @Test void textOverridesContextAndExplicitNullClearsText() throws Exception {
        long id=offer("pui picant","42.50");
        postJson("/v1/offers/query","{\"query\":\"pui picant sub 40 lei\",\"context\":{\"budget_lei\":\"50.00\"}}",null)
            .andExpect(status().isOk()).andExpect(jsonPath("$.results").isEmpty()).andExpect(jsonPath("$.effective_filters.max_price_lei").value("40.00"));
        var result=postJson("/v1/offers/query","{\"query\":\"pui picant sub 40 lei\",\"filters\":{\"max_price_lei\":null},\"context\":{\"budget_lei\":\"30.00\"}}",null)
            .andExpect(status().isOk()).andExpect(jsonPath("$.results[0].offer_id").value("of_"+id)).andExpect(jsonPath("$.effective_filters.max_price_lei").isEmpty()).andReturn();fixture("query",result);
    }
    @Test void savedRestrictionsCannotBeClearedAndExplicitUnverifiedOnly()throws Exception {
        offer("pui","42.50");Client c=client();
        mvc.perform(put("/v1/me/preferences").cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json")
            .content("{\"avoided_allergens\":[\"gluten\"],\"allergen_policy\":\"show_unverified\"}")).andExpect(status().isOk());
        postJson("/v1/offers/query","{\"context\":{},\"filters\":{\"gluten_free\":null}}",c).andExpect(jsonPath("$.results").isEmpty());
        postJson("/v1/offers/query","{\"context\":{},\"allergen_policy\":\"show_unverified\"}",c)
            .andExpect(jsonPath("$.results[0].unverified_allergens[0]").value("gluten"));
    }
    @Test void recommendationsAreDiverseAndExhaustionIsExplicit()throws Exception {
        long a=offer("first","10.00"),b=offer("second","20.00"),c=offer("third","30.00");
        var result=postJson("/v1/recommendations","{\"context\":{}}",null).andExpect(status().isOk())
            .andExpect(jsonPath("$.results.length()").value(3)).andReturn();fixture("recommendations",result);
        var array=mapper.readTree(result.getResponse().getContentAsString()).path("results");
        assertNotEquals(array.get(0).path("location_id"),array.get(1).path("location_id"));
        postJson("/v1/recommendations","{\"context\":{},\"exclude_offer_ids\":[\"of_"+a+"\",\"of_"+b+"\",\"of_"+c+"\"]}",null)
            .andExpect(jsonPath("$.state").value("exhausted"));
    }
    @Test void routingUnavailableDoesNotPretendToMeetWalkingLimit()throws Exception {
        long id=offer("pui","20.00");
        String origin="{\"type\":\"coordinates\",\"lat\":46.77,\"lng\":23.61}";
        postJson("/v1/offers/query","{\"context\":{\"origin\":"+origin+"}}",null)
            .andExpect(jsonPath("$.results[0].walk.status").value("unavailable")).andExpect(jsonPath("$.results[0].walk.min").isEmpty());
        postJson("/v1/offers/query","{\"context\":{\"origin\":"+origin+",\"max_walk_min\":15}}",null).andExpect(jsonPath("$.results").isEmpty());
        mvc.perform(get("/v1/offers/of_"+id+"?origin_type=coordinates&lat=46.77&lng=23.61"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.walk.status").value("unavailable"));
    }
    @Test void unknownGeographyMalformedInputsAndStaleCookiesAreRejected()throws Exception {
        postJson("/v1/offers/query","{\"context\":{\"origin\":{\"type\":\"neighborhood\",\"neighborhood_id\":\"not-verified\"}}}",null).andExpect(status().isUnprocessableEntity());
        postJson("/v1/offers/query","{\"context\":{},\"filters\":{\"max_price_lei\":42.5}}",null).andExpect(status().isUnprocessableEntity());
        postJson("/v1/offers/query","{\"context\":{},\"query\":\"\"}",null).andExpect(status().isOk());
        var c=client();jdbc.update("DELETE FROM anonymous_session WHERE id=?::uuid",c.id());
        postJson("/v1/recommendations","{\"context\":{}}",c).andExpect(status().isUnauthorized());
    }
}
