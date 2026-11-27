package com.foodfinder.journal;

import com.foodfinder.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@IntegrationTest
@AutoConfigureMockMvc
@Transactional
@TestPropertySource(properties="foodfinder.journal.contributions-enabled=true")
class JournalApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JournalService service;
    @Autowired com.foodfinder.csv.PhotoCsv photoCsv;
    static final String TOKEN = "Bearer " + "owner-capability-".repeat(3);
    static final String OTHER_TOKEN = "Bearer " + "different-secret".repeat(3);
    String jpeg;

    @BeforeEach void seed() throws Exception {
        jpeg = jpeg();
        jdbc.update("INSERT INTO restaurant(restaurant_key, name, city, status) VALUES ('journal-r', 'Bistro Mâncare', 'Cluj', 'ACTIVE'), ('journal-other', 'Other', 'Cluj', 'ACTIVE')");
        jdbc.update("""
                INSERT INTO product(product_key, restaurant_id, name, status)
                SELECT 'journal-food', id, 'Paste cu trufe', 'ACTIVE' FROM restaurant WHERE restaurant_key='journal-r'
                """);
        jdbc.update("""
                INSERT INTO product(product_key, restaurant_id, name, status)
                SELECT 'journal-foreign', id, 'Other food', 'ACTIVE' FROM restaurant WHERE restaurant_key='journal-other'
                """);
        jdbc.update("""
                INSERT INTO product(product_key, restaurant_id, name, status)
                SELECT 'journal-draft', id, 'Unpublished', 'DRAFT' FROM restaurant WHERE restaurant_key='journal-r'
                """);
        jdbc.update("INSERT INTO menu(menu_key, restaurant_id, name, status) SELECT 'journal-menu', id, 'Meniu', 'PUBLISHED' FROM restaurant WHERE restaurant_key='journal-r'");
        jdbc.update("""
                INSERT INTO menu_item(menu_id, product_id, restaurant_id, section_name, price, currency, available)
                SELECT m.id, p.id, p.restaurant_id, 'Paste', 35.5, 'RON', true FROM product p, menu m
                WHERE p.product_key='journal-food' AND m.menu_key='journal-menu'
                """);
    }

    @Test void catalogUsesActualStableKeysAndCurrentMenuAvailability() throws Exception {
        mvc.perform(get("/api/journal/capabilities")).andExpect(status().isOk())
                .andExpect(jsonPath("$.contractVersion").value(1)).andExpect(jsonPath("$.contributionsEnabled").value(true));
        mvc.perform(get("/api/journal/catalog/locations")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == 'journal-r')].restaurantId").value("journal-r"));
        mvc.perform(get("/api/journal/catalog/locations/journal-r/dishes")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value("journal-food"))
                .andExpect(jsonPath("$[0].price").value("35.50")).andExpect(jsonPath("$[0].available").value(true));
        jdbc.update("UPDATE menu SET valid_to=current_date-1 WHERE menu_key='journal-menu'");
        mvc.perform(get("/api/journal/catalog/locations/journal-r/dishes"))
                .andExpect(jsonPath("$[0].available").value(false)).andExpect(jsonPath("$[0].price").isEmpty());
    }

    @Test void explicitContributionIsPrivateDurableAndIdempotent() throws Exception {
        UUID id = UUID.randomUUID();
        String body = payload(id, "journal-food");
        submit(body).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.dishName").value("Paste cu trufe")).andExpect(jsonPath("$.imageUrl").isEmpty());
        submit(body).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_photo_submission WHERE id=?", Integer.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT owner_token_hash FROM journal_photo_submission WHERE id=?", String.class, id))
                .hasSize(64).isNotEqualTo(TOKEN.substring(7));
        mvc.perform(get("/api/journal/contributions/" + id).header("Authorization", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.declaredDishName").value("Pastele mele"));
        mvc.perform(get("/api/journal/photos/" + id + ".jpg")).andExpect(status().isNotFound());
        mvc.perform(get("/api/photos/journal-" + id + "/content")).andExpect(status().isNotFound());
        mvc.perform(get("/api/journal/catalog/locations/journal-r/photos")).andExpect(jsonPath("$.length()").value(0));
        submit(body.replace("Pastele mele", "Different")).andExpect(status().isConflict());
        mvc.perform(post("/api/journal/contributions").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", OTHER_TOKEN).content(body)).andExpect(status().isNotFound());
    }

    @Test void ownerAuthAndAdminCsrfAreEnforced() throws Exception {
        UUID id = UUID.randomUUID();
        submit(payload(id, null)).andExpect(status().isCreated());
        mvc.perform(get("/api/journal/contributions/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/journal/contributions/" + id).header("Authorization", OTHER_TOKEN)).andExpect(status().isNotFound());
        mvc.perform(get("/admin/api/journal/contributions")).andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/api/journal/contributions/" + id + "/image.jpg")).andExpect(status().isUnauthorized());
        mvc.perform(post("/admin/api/journal/contributions/" + id + "/review")
                .with(httpBasic("test-admin", "test-password")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\"}")).andExpect(status().isForbidden());
        mvc.perform(get("/admin/api/journal/contributions").with(httpBasic("test-admin", "test-password")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].locationName").value("Bistro Mâncare"));
    }

    @Test void restaurantOnlyApprovalCanBeCorrectedToAProductThenWithdrawnPermanently() throws Exception {
        UUID id = UUID.randomUUID();
        String body = payload(id, null);
        submit(body).andExpect(status().isCreated());
        review(id, "{\"decision\":\"approve\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.dishId").isEmpty()).andExpect(jsonPath("$.reviewer").value("test-admin"));
        mvc.perform(get("/api/journal/photos/" + id + ".jpg")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store")).andExpect(content().contentType(MediaType.IMAGE_JPEG));
        mvc.perform(get("/api/photos/journal-" + id + "/thumbnail")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"));
        review(id, "{\"decision\":\"approve\",\"dishId\":\"journal-food\"}").andExpect(status().isOk());
        review(id, "{\"decision\":\"approve\",\"dishId\":\"journal-food\"}").andExpect(status().isOk());
        mvc.perform(get("/api/journal/contributions/" + id).header("Authorization", TOKEN))
                .andExpect(jsonPath("$.dishId").value("journal-food"))
                .andExpect(jsonPath("$.dishName").value("Paste cu trufe"))
                .andExpect(jsonPath("$.declaredDishName").value("Pastele mele"));
        mvc.perform(get("/api/journal/catalog/locations/journal-r/photos?dishId=journal-food"))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].verification").value("reviewer_confirmed"));
        // Disabling new uploads must not revoke the owner's access/withdrawal.
        var disabled = new JournalService(jdbc, false);
        assertThat(disabled.get(id, TOKEN).status()).isEqualTo("approved");
        assertThat(disabled.withdraw(id, TOKEN).status()).isEqualTo("withdrawn");
        mvc.perform(delete("/api/journal/contributions/" + id).header("Authorization", TOKEN)).andExpect(status().isOk());
        mvc.perform(get("/api/journal/photos/" + id + ".jpg")).andExpect(status().isNotFound());
        mvc.perform(get("/api/photos/journal-" + id + "/content")).andExpect(status().isNotFound());
        mvc.perform(get("/admin/api/journal/contributions/" + id + "/image.jpg")
                .with(httpBasic("test-admin", "test-password"))).andExpect(status().isNotFound());
        review(id, "{\"decision\":\"approve\"}").andExpect(status().isConflict());
        submit(body).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("withdrawn"));
        assertThat(jdbc.queryForObject("SELECT jpeg_bytes FROM journal_photo_submission WHERE id=?", byte[].class, id)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_photo_review WHERE submission_id=?", Integer.class, id)).isEqualTo(3);
    }

    @Test void rejectsCrossRestaurantDishAndProtectsExistingPhotoModeration() throws Exception {
        UUID id = UUID.randomUUID();
        submit(payload(id, "journal-foreign")).andExpect(status().isUnprocessableEntity());
        submit(payload(id, "journal-draft")).andExpect(status().isUnprocessableEntity());
        submit(payload(id, null)).andExpect(status().isCreated());
        review(id, "{\"decision\":\"approve\",\"dishId\":\"journal-foreign\"}").andExpect(status().isUnprocessableEntity());
        mvc.perform(put("/admin/api/photos/journal-" + id).param("status", "ACTIVE")
                .with(httpBasic("test-admin", "test-password"))).andExpect(status().isConflict());
        review(id, "{\"decision\":\"reject\",\"reason\":\"Nu se vede preparatul\"}").andExpect(status().isOk());
        mvc.perform(get("/api/journal/photos/" + id + ".jpg")).andExpect(status().isNotFound());
        mvc.perform(get("/api/journal/contributions/" + id).header("Authorization", TOKEN))
                .andExpect(jsonPath("$.status").value("rejected")).andExpect(jsonPath("$.reviewNote").value("Nu se vede preparatul"));
    }

    @Test void refusesMissingConsentUnknownPrivateFieldsAndBadPhotos() throws Exception {
        String body = payload(UUID.randomUUID(), null);
        submit(body.replace("\"consent\":true", "\"consent\":false")).andExpect(status().isBadRequest());
        submit(body.replace("\"consent\":true", "\"consent\":true,\"privateNote\":\"Secret note\""))
                .andExpect(status().isBadRequest());
        submit(body.replace(jpeg, "bm90IGFuIGltYWdl")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/journal/contributions").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test void legacyPhotoRouteCannotExposePendingBytesEvenIfPhotoStatusWasChanged() throws Exception {
        UUID id = UUID.randomUUID();
        submit(payload(id, null)).andExpect(status().isCreated());
        jdbc.update("UPDATE photo SET status='ACTIVE' WHERE photo_key=?", "journal-"+id);
        mvc.perform(get("/api/photos/journal-" + id + "/content")).andExpect(status().isNotFound());
        mvc.perform(get("/api/photos/journal-" + id + "/thumbnail")).andExpect(status().isNotFound());
    }

    @Test void adminReviewPageUsesSessionCsrfAndNoStore() throws Exception {
        mvc.perform(get("/admin/journal").with(httpBasic("test-admin", "test-password")))
                .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Contribuții din jurnal")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("csrf-token")))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    }


    @Test void staleModerationIsRejectedAndExactRetryIsSafe() throws Exception {
        UUID id = UUID.randomUUID();
        submit(payload(id, null)).andExpect(status().isCreated());
        review(id, "{\"decision\":\"approve\",\"expectedRevision\":0}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
        review(id, "{\"decision\":\"approve\",\"expectedRevision\":0}").andExpect(status().isOk());
        review(id, "{\"decision\":\"reject\",\"reason\":\"Changed\",\"expectedRevision\":0}")
                .andExpect(status().isConflict());
        review(id, "{\"decision\":\"reject\",\"reason\":\" \"}").andExpect(status().isBadRequest());
    }

    @Test void csvCannotChangeJournalAssociationsOrCreateJournalPhotos() throws Exception {
        UUID id = UUID.randomUUID();
        submit(payload(id, "journal-food")).andExpect(status().isCreated());
        review(id, "{\"decision\":\"approve\",\"dishId\":\"journal-food\"}").andExpect(status().isOk());
        String csv = "photo_key,restaurant_key,product_key,source_type,external_url,is_primary,status\n"
                + "journal-" + id + ",journal-other,journal-foreign,UPLOAD,,false,ACTIVE\n";
        for (boolean dryRun : new boolean[]{true, false}) {
            assertThat(photoCsv.parse(new java.io.StringReader(csv), dryRun).errors()).isNotEmpty();
        }
        String create = "photo_key,restaurant_key,source_type,external_url,status\n"
                + "invented-photo,journal-r,USER_CONTRIBUTED,https://example.com/photo.jpg,ACTIVE\n";
        assertThat(photoCsv.parse(new java.io.StringReader(create), false).errors()).isNotEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM photo WHERE photo_key='invented-photo'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT p.product_key FROM photo ph JOIN product p ON p.id=ph.product_id WHERE ph.photo_key=?", String.class, "journal-"+id))
                .isEqualTo("journal-food");
    }

    @Test void ordinaryPhotoCsvStillRoundTripsAfterJournalContributionsExist() throws Exception {
        UUID id = UUID.randomUUID();
        submit(payload(id, null)).andExpect(status().isCreated());
        review(id, "{\"decision\":\"approve\"}").andExpect(status().isOk());
        jdbc.update("""
                INSERT INTO photo(photo_key, restaurant_id, source_type, external_url, status)
                SELECT 'ordinary-photo', id, 'IMPORTED_URL', 'https://example.com/photo.jpg', 'ACTIVE'
                FROM restaurant WHERE restaurant_key='journal-r'
                """);
        var exported = new java.io.StringWriter();
        photoCsv.write(exported);
        assertThat(exported.toString()).contains("ordinary-photo").doesNotContain("journal-"+id).doesNotContain("USER_CONTRIBUTED");
        assertThat(photoCsv.parse(new java.io.StringReader(exported.toString()), false).errors()).isEmpty();
        assertThat(service.get(id, TOKEN).status()).isEqualTo("approved");
    }

    @Test void capacityLimitsExemptExactRetriesAndPreventAdditionalRows() throws Exception {
        var limited = new JournalService(jdbc, true);
        org.springframework.test.util.ReflectionTestUtils.setField(limited, "maxPending", 1L);
        UUID id = UUID.randomUUID();
        var request = new JournalDtos.Submit(id, "journal-r", null, "Test", java.time.LocalDate.of(2026,9,22), jpeg, true);
        assertThat(limited.submit(request, TOKEN).created()).isTrue();
        assertThat(limited.submit(request, TOKEN).created()).isFalse();
        var another = new JournalDtos.Submit(UUID.randomUUID(), "journal-r", null, "Test", request.visitedOn(), jpeg, true);
        assertThatThrownBy(() -> limited.submit(another, TOKEN)).isInstanceOfSatisfying(JournalException.class,
                e -> assertThat(e.status()).isEqualTo(503));
        org.springframework.test.util.ReflectionTestUtils.setField(limited, "maxPending", 500L);
        org.springframework.test.util.ReflectionTestUtils.setField(limited, "maxStoredBytes", 1L);
        assertThatThrownBy(() -> limited.submit(another, TOKEN)).isInstanceOfSatisfying(JournalException.class,
                e -> assertThat(e.status()).isEqualTo(503));
    }

    String payload(UUID id, String dish) {
        return "{\"id\":\""+id+"\",\"locationId\":\"journal-r\",\"dishId\":"
                +(dish == null ? "null" : "\""+dish+"\"")+",\"declaredDishName\":\"Pastele mele\","
                +"\"visitedOn\":\"2026-09-22\",\"imageBase64\":\""+jpeg+"\",\"consent\":true}";
    }
    org.springframework.test.web.servlet.ResultActions submit(String body) throws Exception {
        return mvc.perform(post("/api/journal/contributions").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", TOKEN).content(body));
    }
    org.springframework.test.web.servlet.ResultActions review(UUID id, String body) throws Exception {
        if (!body.contains("expectedRevision")) {
            long revision = jdbc.queryForObject("SELECT revision FROM journal_photo_submission WHERE id=?", Long.class, id);
            body = body.substring(0, body.length()-1) + ",\"expectedRevision\":" + revision + "}";
        }
        return mvc.perform(post("/admin/api/journal/contributions/" + id + "/review")
                .with(httpBasic("test-admin", "test-password")).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
    static String jpeg() throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(24, 16, BufferedImage.TYPE_INT_RGB), "JPEG", out);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
