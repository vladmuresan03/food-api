package com.foodfinder.restrictions;

import com.foodfinder.IntegrationTest;
import com.foodfinder.personal.Preferences;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;

@IntegrationTest @AutoConfigureMockMvc
class OfferEvidencePersistenceTest {
    @Autowired JdbcTemplate jdbc; @Autowired OfferEvidenceStore evidence;
    @Autowired StrictOfferFilter filter; @Autowired MockMvc mvc;
    long restaurant,menu,product,offer,otherProduct,otherMenu,otherOffer;
    String key;
    @BeforeEach void fixtures() {
        key="evidence-"+UUID.randomUUID();
        restaurant=jdbc.queryForObject("INSERT INTO restaurant(restaurant_key,name,status) VALUES (?,'Test fixture','ACTIVE') RETURNING id",Long.class,key);
        menu=jdbc.queryForObject("INSERT INTO menu(menu_key,restaurant_id,name,status) VALUES (?,?,'Fixture menu','PUBLISHED') RETURNING id",Long.class,key,restaurant);
        otherMenu=jdbc.queryForObject("INSERT INTO menu(menu_key,restaurant_id,name,status) VALUES (?,?,'Other menu','PUBLISHED') RETURNING id",Long.class,key+"-other",restaurant);
        product=jdbc.queryForObject("INSERT INTO product(product_key,restaurant_id,name,status) VALUES (?,?,'Fixture dish','ACTIVE') RETURNING id",Long.class,key,restaurant);
        otherProduct=jdbc.queryForObject("INSERT INTO product(product_key,restaurant_id,name,status) VALUES (?,?,'Other dish','ACTIVE') RETURNING id",Long.class,key+"-other",restaurant);
        offer=jdbc.queryForObject("INSERT INTO menu_item(menu_id,product_id,restaurant_id,price) VALUES (?,?,?,42.50) RETURNING id",Long.class,menu,product,restaurant);
        otherOffer=jdbc.queryForObject("INSERT INTO menu_item(menu_id,product_id,restaurant_id,price) VALUES (?,?,?,45.50) RETURNING id",Long.class,otherMenu,product,restaurant);
    }
    @AfterEach void cleanup() { jdbc.update("DELETE FROM restaurant WHERE id=?",restaurant); }
    OfferEvidence verified() {
        return new OfferEvidence(List.of("orez","peste"),"partial","staff","test fixture verification",Instant.parse("2026-01-01T00:00:00Z"),List.of(
            new OfferEvidence.Claim("diet","pescatarian","present"),
            new OfferEvidence.Claim("allergen","gluten","absent"),
            new OfferEvidence.Claim("allergen","peste","present"),
            new OfferEvidence.Claim("ingredient","ceapa","absent")));
    }
    @Test void verifiedPerOfferSurvivesPriceButNotRecipeChanges() throws Exception {
        assertEquals("unknown",evidence.read(offer).completeness());
        evidence.recordVerified(offer,evidence.fingerprint(offer),verified());
        var p=Preferences.parse(Map.of("diet","pescatarian","gluten_free",true,"avoided_ingredients",List.of("ceapa")));
        assertTrue(filter.evaluate(evidence.read(offer),p,Preferences.defaults(),null).eligible());
        assertFalse(filter.evaluate(evidence.read(otherOffer),p,Preferences.defaults(),null).eligible());
        String fingerprint=evidence.fingerprint(offer);
        jdbc.update("UPDATE menu_item SET price=43.75 WHERE id=?",offer);
        assertEquals(fingerprint,evidence.fingerprint(offer));assertEquals("partial",evidence.read(offer).completeness());
        String json=mvc.perform(get("/v1/offers/of_"+offer)).andExpect(status().isOk())
            .andExpect(jsonPath("$.price_lei").value("43.75")).andExpect(jsonPath("$.recipe.diet_tags[0]").value("pescatarian"))
            .andExpect(jsonPath("$.allergens[0].status").value("absent")).andExpect(jsonPath("$.allergen_flags[0]").value("peste"))
            .andReturn().getResponse().getContentAsString();
        Files.createDirectories(Path.of("target/personal-contract"));Files.writeString(Path.of("target/personal-contract/verified-offer.json"),json);
        jdbc.update("INSERT INTO product_ingredient(product_id,position,name) VALUES (?,1,'new recipe ingredient')",product);
        assertEquals("unknown",evidence.read(offer).completeness());
        assertFalse(filter.evaluate(evidence.read(offer),p,Preferences.defaults(),"show_unverified").eligible());
        assertThrows(IllegalArgumentException.class,()->evidence.recordVerified(offer,fingerprint,verified()));
    }
    @Test void rejectsUnverifiedDeclarationsAndInvalidatesSpiceChanges() {
        assertThrows(IllegalArgumentException.class,()->evidence.recordVerified(offer,evidence.fingerprint(offer),OfferEvidence.unknown()));
        evidence.recordVerified(offer,evidence.fingerprint(offer),verified());
        jdbc.update("UPDATE menu_item SET spice_level=2 WHERE id=?",offer);
        assertEquals("unknown",evidence.read(offer).completeness());
    }
    @Test void databasePreventsRetargetingAndCascadesEvidence() {
        evidence.recordVerified(offer,evidence.fingerprint(offer),verified());
        assertThrows(DataIntegrityViolationException.class,()->jdbc.update("UPDATE menu_item SET product_id=? WHERE id=?",otherProduct,offer));
        assertThrows(DataIntegrityViolationException.class,()->jdbc.update("UPDATE menu_item SET menu_id=? WHERE id=?",otherMenu,offer));
        jdbc.update("DELETE FROM menu_item WHERE id=?",offer);
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM offer_verified_claim WHERE offer_id=?",Integer.class,offer));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM offer_recipe_evidence WHERE offer_id=?",Integer.class,offer));
    }
    @Test void adminRetargetReturnsConflictButPriceEditStillWorks() throws Exception {
        mvc.perform(put("/admin/api/menu-items/"+offer).with(user("admin").roles("ADMIN"))
            .contentType("application/json").content("{\"menuKey\":\""+key+"\",\"productKey\":\""+key+"-other\",\"price\":43.75}"))
            .andExpect(status().isConflict());
        mvc.perform(put("/admin/api/menu-items/"+offer).with(user("admin").roles("ADMIN"))
            .contentType("application/json").content("{\"menuKey\":\""+key+"\",\"productKey\":\""+key+"\",\"price\":43.75}"))
            .andExpect(status().isOk());
        assertEquals(product,jdbc.queryForObject("SELECT product_id FROM menu_item WHERE id=?",Long.class,offer));
    }
}
