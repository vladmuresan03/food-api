package com.foodfinder.accounts;

import com.foodfinder.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@IntegrationTest
@AutoConfigureMockMvc
@Transactional
class UserAuthAndSyncTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthRateLimiter rateLimiter;

    @BeforeEach
    void resetRateLimiter() {
        rateLimiter.clear();
    }

    @Test
    void registerLoginProfileSyncConflictIsolationLogoutAndDeleteWorkEndToEnd() throws Exception {
        // Validation guards
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"invalid-email","password":"password123","displayName":"Vlad"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_EMAIL"));

        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"vlad@example.com","password":"short","displayName":"Vlad"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WEAK_PASSWORD"));

        // Register first user
        String regJson = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"  Vlad.Test@Example.com ","password":"ParolaBuna123","displayName":"Vlad Cluj","deviceLabel":"Pixel 11 Pro"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.user.email").value("vlad.test@example.com"))
                .andExpect(jsonPath("$.user.displayName").value("Vlad Cluj"))
                .andExpect(jsonPath("$.user.syncRevision").value(1))
                .andReturn().getResponse().getContentAsString();
        String token1 = mapper.readTree(regJson).get("token").asString();
        assertThat(token1).hasSizeGreaterThanOrEqualTo(32);

        // Duplicate email (case-insensitive) -> 409
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"vlad.test@example.com","password":"ParolaBuna123","displayName":"Other"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMAIL_TAKEN"));

        // Wrong password and missing email return identical 401 INVALID_CREDENTIALS
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"vlad.test@example.com","password":"WrongPassword"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"nobody@example.com","password":"WrongPassword"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        // Second device login
        String login2Json = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"VLAD.TEST@example.com","password":"ParolaBuna123","deviceLabel":"Tablet"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.email").value("vlad.test@example.com"))
                .andReturn().getResponse().getContentAsString();
        String token2 = mapper.readTree(login2Json).get("token").asString();
        assertThat(token2).isNotEqualTo(token1);

        // Strict isolation: ROLE_USER token MUST NOT authorize /admin/api/**
        mvc.perform(get("/admin/api/daily-menus")
                        .header("Authorization", "Bearer " + token1))
                .andExpect(status().isUnauthorized());

        // Unauthenticated /api/me -> 401 JSON
        mvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // GET /api/me
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("Vlad Cluj"));

        // GET initial sync snapshot (revision 1)
        mvc.perform(get("/api/me/sync").header("Authorization", "Bearer " + token1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.entries").isArray());

        // PUT sync from device 1 (baseRevision 1 -> 2)
        String syncBody = """
                {
                  "baseRevision": 1,
                  "tasteProfile": {"diet": "none", "likes": ["ciorbă"], "maxBudgetLei": 45},
                  "tasteProfileUpdatedAt": 1765400000000,
                  "dishStates": {"perla::ciorba": {"restaurantKey": "perla", "productKey": "ciorba", "saved": true, "updatedAt": 1765400000000}},
                  "entries": [{"id": "e1", "date": "2026-12-10", "title": "Prânz bun", "createdAt": 1765400000000, "updatedAt": 1765400000000}],
                  "deletedEntries": {"old-1": 1765300000000}
                }
                """;
        mvc.perform(put("/api/me/sync")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(syncBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value(2))
                .andExpect(jsonPath("$.entries[0].title").value("Prânz bun"))
                .andExpect(jsonPath("$.deletedEntries['old-1']").value(1765300000000L));

        // Stale PUT from device 2 with baseRevision 1 -> 409 Conflict carrying serverSnapshot rev 2
        mvc.perform(put("/api/me/sync")
                        .header("Authorization", "Bearer " + token2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(syncBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SYNC_CONFLICT"))
                .andExpect(jsonPath("$.serverSnapshot.revision").value(2))
                .andExpect(jsonPath("$.serverSnapshot.entries[0].id").value("e1"));

        // PATCH /api/me updates name & password and revokes other session (token2)
        mvc.perform(patch("/api/me")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"displayName":"Vlad M.","currentPassword":"ParolaBuna123","newPassword":"ParolaNoua456"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("Vlad M."));

        // token2 is now revoked immediately
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token2))
                .andExpect(status().isUnauthorized());

        // token1 still works; wrong password on DELETE -> 401
        mvc.perform(delete("/api/me")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"password":"ParolaBuna123"}
                                """))
                .andExpect(status().isUnauthorized());

        // Valid password on DELETE -> 204 and cascades sessions + sync
        mvc.perform(delete("/api/me")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"password":"ParolaNoua456"}
                                """))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token1))
                .andExpect(status().isUnauthorized());

        // Re-registering deleted email succeeds cleanly
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"vlad.test@example.com","password":"ParolaNoua789","displayName":"Vlad Reborn"}
                                """))
                .andExpect(status().isCreated());
    }

    @Test
    void logoutRevokesSessionAndRateLimiterBlocksLoginBruteForce() throws Exception {
        String reg = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"rate@example.com","password":"ParolaSigura1","displayName":"Rate User"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode node = mapper.readTree(reg);
        String token = node.get("token").asString();

        mvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());

        // 10 failed login attempts allowed (401), 11th triggers 429 RATE_LIMITED
        for (int i = 0; i < 10; i++) {
            mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"rate@example.com","password":"wrong-password"}
                                    """))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"rate@example.com","password":"wrong-password"}
                                """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    @Test
    void publicCompliancePagesRenderAndWebAccountDeletionWorks() throws Exception {
        mvc.perform(get("/confidentialitate"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Politica de confidențialitate")))
                .andExpect(content().string(containsString("/cont/stergere")));

        mvc.perform(get("/cont/stergere"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Ștergere definitivă a contului")))
                .andExpect(content().string(containsString("autocomplete=\"current-password\"")));

        String reg = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"webdel@example.com","password":"DeleteMe123","displayName":"Web Del"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String token = mapper.readTree(reg).get("token").asString();

        mvc.perform(post("/cont/stergere")
                        .with(csrf())
                        .param("email", "webdel@example.com")
                        .param("password", "DeleteMe123"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("șterse definitiv")));

        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }
}
