package com.foodfinder.accounts;

import com.foodfinder.IntegrationTest;
import com.foodfinder.csv.MenuCsv;
import com.foodfinder.csv.MenuItemCsv;
import com.foodfinder.csv.ProductCsv;
import com.foodfinder.csv.RestaurantCsv;
import com.foodfinder.group.LunchOptions;
import com.foodfinder.publicapi.PublicApiService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.StringReader;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@IntegrationTest
@AutoConfigureMockMvc
@Transactional
class UserAuthAndSyncTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthRateLimiter rateLimiter;
    @Autowired RestaurantCsv restaurantCsv;
    @Autowired MenuCsv menuCsv;
    @Autowired ProductCsv productCsv;
    @Autowired MenuItemCsv menuItemCsv;
    @Autowired LunchOptions lunchOptions;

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

    @Test
    void activeSessionsListRevokeKeepCurrentAndCrossUserIsolationWork() throws Exception {
        String regA = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"sess-a@example.com","password":"ParolaBuna123","displayName":"Ana","deviceLabel":"Pixel 11"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String tokenA1 = mapper.readTree(regA).get("token").asString();

        String loginA2 = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"sess-a@example.com","password":"ParolaBuna123","deviceLabel":"Web · Chrome (macOS)"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String tokenA2 = mapper.readTree(loginA2).get("token").asString();

        String loginA3 = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"sess-a@example.com","password":"ParolaBuna123","deviceLabel":"iPad Safari"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String tokenA3 = mapper.readTree(loginA3).get("token").asString();

        // Register separate user B
        String regB = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"sess-b@example.com","password":"ParolaBuna123","displayName":"Bogdan"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String tokenB = mapper.readTree(regB).get("token").asString();

        // User A lists all 3 active sessions, current session first
        String sessionsJson = mvc.perform(get("/api/me/sessions").header("Authorization", "Bearer " + tokenA1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].current").value(true))
                .andExpect(jsonPath("$[0].deviceLabel").value("Pixel 11"))
                .andReturn().getResponse().getContentAsString();
        JsonNode sessions = mapper.readTree(sessionsJson);
        String otherSessionId = sessions.get(1).get("id").asString();

        // User B cannot revoke User A's session
        mvc.perform(delete("/api/me/sessions/" + otherSessionId)
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound());

        // User A revokes one specific other session
        mvc.perform(delete("/api/me/sessions/" + otherSessionId)
                        .header("Authorization", "Bearer " + tokenA1))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/me/sessions").header("Authorization", "Bearer " + tokenA1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // User A revokes all OTHER sessions with keepCurrent=true
        mvc.perform(post("/api/auth/logout-all?keepCurrent=true")
                        .header("Authorization", "Bearer " + tokenA1))
                .andExpect(status().isNoContent());

        // Current session A1 stays valid; A2 and A3 are revoked
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + tokenA1))
                .andExpect(status().isOk());
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + tokenA2))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + tokenA3))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void webCookieLoginTasteProfileOnPranzAndOpenRedirectProtectionWork() throws Exception {
        // Guest page renders both forms with modern autofill semantics
        mvc.perform(get("/cont"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("autocomplete=\"username\"")))
                .andExpect(content().string(containsString("autocomplete=\"current-password\"")))
                .andExpect(content().string(containsString("autocomplete=\"new-password\"")));

        // Register via web form with malicious next URL -> must redirect safely to /cont
        var regResult = mvc.perform(post("/cont/register")
                        .with(csrf())
                        .param("displayName", "Ioana Cluj")
                        .param("email", "ioana.web@example.com")
                        .param("password", "ParolaWeb123")
                        .param("next", "https://evil.example/phish"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string(HttpHeaders.LOCATION, "/cont"))
                .andReturn();

        String setCookie = regResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotNull();
        assertThat(setCookie).contains("HttpOnly");
        assertThat(setCookie).contains("SameSite=Lax");
        String cookiePair = setCookie.split(";")[0];
        String[] kv = cookiePair.split("=", 2);
        Cookie webCookie = new Cookie(kv[0], kv[1]);

        // Also log in via Bearer to push a synced TasteProfile (as Android does)
        String mobileLogin = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"ioana.web@example.com","password":"ParolaWeb123","deviceLabel":"Android Phone"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String mobileToken = mapper.readTree(mobileLogin).get("token").asString();

        mvc.perform(put("/api/me/sync")
                        .header("Authorization", "Bearer " + mobileToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "baseRevision": 1,
                                  "tasteProfile": {
                                    "diet": "vegetarian",
                                    "maxBudgetLei": 40,
                                    "likes": ["ramen", "pizza"],
                                    "strictAllergens": ["peanuts"]
                                  },
                                  "tasteProfileUpdatedAt": 1700000000000,
                                  "dishStates": {},
                                  "entries": [],
                                  "deletedEntries": {}
                                }
                                """))
                .andExpect(status().isOk());

        // /cont renders signed-in dashboard with TasteProfile and both active sessions
        mvc.perform(get("/cont").cookie(webCookie))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Ioana Cluj")))
                .andExpect(content().string(containsString("Vegetarian")))
                .andExpect(content().string(containsString("Buget max. 40 lei")))
                .andExpect(content().string(containsString("Android Phone")));

        // /cont/stare exposes authenticated state as JSON without leaking token
        mvc.perform(get("/cont/stare").cookie(webCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.user.displayName").value("Ioana Cluj"))
                .andExpect(jsonPath("$.taste.diet").value("vegetarian"))
                .andExpect(jsonPath("$.taste.maxBudgetLei").value(40));

        // /pranz shows user pill + synced TasteProfile bar
        mvc.perform(get("/pranz").cookie(webCookie))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Ioana Cluj")))
                .andExpect(content().string(containsString("id=\"taste-profile-bar\"")))
                .andExpect(content().string(containsString("Aplică profilul")));

        // /cont/logout revokes web session cleanly
        mvc.perform(post("/cont/logout").with(csrf()).cookie(webCookie))
                .andExpect(status().is3xxRedirection());

        mvc.perform(get("/cont/stare").cookie(webCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));
    }

    @Test
    void webAccountLinksGroupPollsAcrossDevicesAndShowsMyPolls() throws Exception {
        LocalDate tomorrow = PublicApiService.todayBucharest().plusDays(1);
        restaurantCsv.parse(new StringReader("""
                restaurant_key,name,address_line,city,latitude,longitude,status
                test-poll-acc,Bistro Poll Account,Str. Eroilor 5,Cluj-Napoca,46.7700,23.5900,ACTIVE
                """), false);
        menuCsv.parse(new StringReader("""
                menu_key,restaurant_key,name,menu_type,status
                test-poll-acc-perm,test-poll-acc,Meniu Permanent,PERMANENT,PUBLISHED
                """), false);
        productCsv.parse(new StringReader("""
                product_key,restaurant_key,name,description,tags,status
                poll-acc-pasta,test-poll-acc,Paste carbonara,Paste proaspete,,ACTIVE
                """), false);
        menuItemCsv.parse(new StringReader("""
                menu_key,product_key,section_name,price,currency,available,sort_order
                test-poll-acc-perm,poll-acc-pasta,Paste,38.00,RON,true,1
                """), false);

        String optionId = lunchOptions.on(tomorrow).stream()
                .filter(o -> "test-poll-acc".equals(o.restaurantKey()))
                .findFirst()
                .orElseThrow()
                .id();

        // Host signs up on web
        var hostReg = mvc.perform(post("/cont/register")
                        .with(csrf())
                        .param("displayName", "Mihai Host")
                        .param("email", "mihai.host@example.com")
                        .param("password", "ParolaHost123"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        String[] hostKv = hostReg.getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";")[0].split("=", 2);
        Cookie hostWebCookie = new Cookie(hostKv[0], hostKv[1]);

        // Colleague signs up on web
        var peerReg = mvc.perform(post("/cont/register")
                        .with(csrf())
                        .param("displayName", "Elena Colega")
                        .param("email", "elena.peer@example.com")
                        .param("password", "ParolaPeer123"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        String[] peerKv = peerReg.getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";")[0].split("=", 2);
        Cookie peerWebCookie = new Cookie(peerKv[0], peerKv[1]);

        // Host creates a poll using browser token A
        Cookie browserA = new Cookie("ff_group", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        String createdJson = mvc.perform(post("/grup")
                        .with(csrf())
                        .cookie(hostWebCookie, browserA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(java.util.Map.of(
                                "date", tomorrow.toString(),
                                "departure", "12:30",
                                "meetingPoint", "Piața Unirii",
                                "expected", 4,
                                "options", List.of(optionId)))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String pollId = mapper.readTree(createdJson).get("id").asString();

        // Poll appears in Host's /cont AND /grup/nou active polls strip
        mvc.perform(get("/cont").cookie(hostWebCookie))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Bistro Poll Account")))
                .andExpect(content().string(containsString("/grup/" + pollId)));

        mvc.perform(get("/grup/nou").cookie(hostWebCookie, browserA))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Sondajele tale active")))
                .andExpect(content().string(containsString("/grup/" + pollId)));

        // Cross-device organizer check: Host opens poll with a DIFFERENT browser cookie B -> STILL organizer!
        Cookie browserB = new Cookie("ff_group", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        mvc.perform(get("/grup/" + pollId + "/stare").cookie(hostWebCookie, browserB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.organizer").value(true));

        // Colleague opens poll -> page prefills data-account-name="Elena Colega"
        mvc.perform(get("/grup/" + pollId).cookie(peerWebCookie, browserB))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-account-name=\"Elena Colega\"")));

        // Colleague votes -> poll appears in Colleague's /cont ("Sondajele mele")
        Cookie peerBrowser = new Cookie("ff_group", "ccccccccccccccccccccccccccccccccccccccccccc");
        mvc.perform(post("/grup/" + pollId + "/vot")
                        .with(csrf())
                        .cookie(peerWebCookie, peerBrowser)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"nickname":"Elena Colega","pass":false,"choices":["test-poll-acc"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.votes[0].mine").value(true));

        mvc.perform(get("/cont").cookie(peerWebCookie))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Bistro Poll Account")))
                .andExpect(content().string(containsString("/grup/" + pollId)));
    }
}
