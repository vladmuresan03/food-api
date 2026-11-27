package com.foodfinder.personal;

import com.foodfinder.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.*;
import tools.jackson.databind.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;

@IntegrationTest
@AutoConfigureMockMvc
@TestPropertySource(properties={"foodfinder.personal.allowed-origins=https://food.treloc.com", "foodfinder.personal.session-ttl=180d"})
class PersonalPersistenceTest {
    static final String ORIGIN="https://food.treloc.com";
    @Autowired MockMvc mvc; @Autowired JdbcTemplate jdbc; @Autowired ObjectMapper mapper;
    @Autowired PreferencesStore store;
    record Client(Cookie cookie,String csrf,String id) {}
    List<String> ids=new ArrayList<>();
    @AfterEach void cleanup() { for(String id:ids) jdbc.update("DELETE FROM anonymous_session WHERE id=?::uuid",id); }
    Client create() throws Exception {
        var response=mvc.perform(post("/v1/session").header("Origin",ORIGIN).header("X-FF-Client","1"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
            .andExpect(header().string("Access-Control-Allow-Origin",ORIGIN))
            .andExpect(header().string("Access-Control-Allow-Credentials","true")).andReturn().getResponse();
        JsonNode body=mapper.readTree(response.getContentAsString());
        Cookie cookie=response.getCookie("ff_session");assertNotNull(cookie);
        assertTrue(cookie.isHttpOnly());assertTrue(cookie.getSecure());assertEquals("/v1",cookie.getPath());
        assertEquals("Lax",cookie.getAttribute("SameSite"));assertNull(cookie.getDomain());
        assertEquals(180*24*60*60,cookie.getMaxAge());assertNull(response.getCookie("JSESSIONID"));
        ids.add(body.path("session_id").asText());
        return new Client(cookie,body.path("csrf_token").asText(),body.path("session_id").asText());
    }
    ResultActions putPrefs(Client c,String json) throws Exception {
        return mvc.perform(put("/v1/me/preferences").cookie(c.cookie()).header("Origin",ORIGIN)
            .header("X-FF-CSRF",c.csrf()).contentType("application/json").content(json));
    }
    @Test void persistsAcrossServiceInstancesAndIsolatesOwners() throws Exception {
        Client a=create(),b=create();
        String data="""
            {"diet":"pescatarian","gluten_free":true,"avoided_ingredients":[" Ceapa "],
             "avoided_allergens":["lactate"],"spice_preference":3,"usual_budget_lei":"42.50"}
            """;
        var first=putPrefs(a,data).andExpect(status().isOk()).andExpect(jsonPath("$.spice_set").value(true)).andReturn().getResponse();
        String updated=mapper.readTree(first.getContentAsString()).path("updated_at").asText();
        putPrefs(a,data).andExpect(jsonPath("$.updated_at").value(updated));
        mvc.perform(get("/v1/me/preferences").cookie(a.cookie())).andExpect(jsonPath("$.diet").value("pescatarian"))
            .andExpect(jsonPath("$.avoided_ingredients[0]").value("ceapa"));
        mvc.perform(get("/v1/me/preferences").cookie(b.cookie())).andExpect(jsonPath("$.diet").value("none"));
        var newSessions=new AnonymousSessions(jdbc,new PersonalSettings(Duration.ofDays(180),true,List.of(ORIGIN)),Clock.systemUTC());
        var session=newSessions.find(a.cookie().getValue()).orElseThrow();
        assertEquals("42.50",new PreferencesStore(jdbc,mapper,Clock.systemUTC()).read(session).preferences().usual_budget_lei());
        assertEquals(AnonymousSessions.hash(a.cookie().getValue()),jdbc.queryForObject("SELECT token_hash FROM anonymous_session WHERE id=?::uuid",String.class,a.id()));
        assertNotEquals(a.cookie().getValue(),a.id());
        assertEquals(404,assertThrows(PersonalError.class,()->AnonymousSessions.requireOwner(session,UUID.fromString(b.id()))).status);
        putPrefs(a,"{}").andExpect(jsonPath("$.diet").value("none")).andExpect(jsonPath("$.spice_set").value(false))
            .andExpect(jsonPath("$.gluten_free").value(false));
        putPrefs(a,"{\"owner_session_id\":\""+b.id()+"\"}").andExpect(status().isUnprocessableEntity());
    }
    @Test void renewsExistingAndDoesNotResurrectExpiredSession() throws Exception {
        Client a=create();
        jdbc.update("UPDATE anonymous_session SET created_at=now()-interval '2 days', expires_at=now()+interval '1 day' WHERE id=?::uuid",a.id());
        mvc.perform(post("/v1/session").cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-Client","1"))
            .andExpect(jsonPath("$.session_id").value(a.id())).andExpect(jsonPath("$.csrf_token").value(a.csrf()));
        assertTrue(jdbc.queryForObject("SELECT expires_at>now()+interval '179 days' FROM anonymous_session WHERE id=?::uuid",Boolean.class,a.id()));
        jdbc.update("UPDATE anonymous_session SET expires_at=now()-interval '1 day' WHERE id=?::uuid",a.id());
        mvc.perform(get("/v1/me/preferences").cookie(a.cookie())).andExpect(status().isUnauthorized());
        var response=mvc.perform(post("/v1/session").cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-Client","1"))
            .andExpect(status().isOk()).andReturn().getResponse();
        String newId=mapper.readTree(response.getContentAsString()).path("session_id").asText();ids.add(newId);assertNotEquals(a.id(),newId);
    }
    @Test void csrfOriginAndAdminSeparation() throws Exception {
        Client a=create(),b=create();
        mvc.perform(post("/v1/session").header("Origin",ORIGIN)).andExpect(status().isForbidden());
        mvc.perform(post("/v1/session").header("X-FF-Client","1")).andExpect(status().isForbidden());
        mvc.perform(post("/v1/session").header("Origin","https://evil.example").header("X-FF-Client","1")).andExpect(status().isForbidden());
        mvc.perform(put("/v1/me/preferences").cookie(a.cookie()).header("Origin",ORIGIN).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
        mvc.perform(put("/v1/me/preferences").cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",b.csrf())
            .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        mvc.perform(put("/v1/me/preferences").cookie(a.cookie()).header("X-FF-CSRF",a.csrf()).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
        mvc.perform(get("/v1/me/preferences").with(user("admin").roles("ADMIN"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/me/preferences").cookie(new Cookie("ff_session",a.id()))).andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/api/restaurants").cookie(a.cookie())).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/restaurants")).andExpect(status().isOk());
        mvc.perform(get("/v1/neighborhoods")).andExpect(status().isOk());
        mvc.perform(options("/v1/me/preferences").header("Origin",ORIGIN).header("Access-Control-Request-Method","PUT")
            .header("Access-Control-Request-Headers","Content-Type,X-FF-CSRF")).andExpect(status().isOk())
            .andExpect(header().string("Access-Control-Allow-Credentials","true"));
        mvc.perform(options("/v1/me/preferences").header("Origin","https://food-cluj.lovable.app")
            .header("Access-Control-Request-Method","PUT")).andExpect(status().isForbidden());
    }
    @Test void validatesPayloadAndExportsContractFixtures() throws Exception {
        Client c=create();
        for(String json:List.of("{","null","[]","{\"diet\":\"fara_gluten\"}","{\"gluten_free\":null}",
            "{\"spice_preference\":0}","{\"spice_preference\":2.5}","{\"usual_budget_lei\":42.5}",
            "{\"usual_budget_lei\":\"42.5\"}","{\"avoided_ingredients\":[\"ceapa\",\" Ceapa \"]}","{\"avoided_allergens\":[\"milk\"]}"))
            putPrefs(c,json).andExpect(status().isUnprocessableEntity());
        Path directory=Path.of("target/personal-contract");Files.createDirectories(directory);
        String prefs=putPrefs(c,"{\"diet\":\"no_red_meat\",\"gluten_free\":true}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Files.writeString(directory.resolve("preferences.json"),prefs);
        String session=mvc.perform(post("/v1/session").cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-Client","1"))
            .andExpect(jsonPath("$.has_preferences").value(true)).andReturn().getResponse().getContentAsString();
        Files.writeString(directory.resolve("session.json"),session);
    }
}
