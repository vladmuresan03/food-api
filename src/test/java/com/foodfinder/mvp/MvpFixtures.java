package com.foodfinder.mvp;

import com.foodfinder.restrictions.*;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.*;
import tools.jackson.databind.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public abstract class MvpFixtures {
    protected static final String ORIGIN="https://food.treloc.com";
    @Autowired protected MockMvc mvc;@Autowired protected JdbcTemplate jdbc;@Autowired protected ObjectMapper mapper;
    @Autowired protected OfferEvidenceStore evidence;
    protected List<Long> restaurants=new ArrayList<>();protected List<String> sessions=new ArrayList<>();
    public record Client(Cookie cookie,String csrf,String id) {}
    protected Client client() throws Exception {
        var response=mvc.perform(post("/v1/session").header("Origin",ORIGIN).header("X-FF-Client","1")).andExpect(status().isOk()).andReturn().getResponse();
        var body=mapper.readTree(response.getContentAsString());sessions.add(body.path("session_id").asText());
        return new Client(response.getCookie("ff_session"),body.path("csrf_token").asText(),body.path("session_id").asText());
    }
    protected long offer(String name,String price) {
        String key="mvp-"+UUID.randomUUID();
        long r=jdbc.queryForObject("INSERT INTO restaurant(restaurant_key,name,status,latitude,longitude) VALUES (?,'Synthetic test restaurant','ACTIVE',46.77,23.6) RETURNING id",Long.class,key);restaurants.add(r);
        long m=jdbc.queryForObject("INSERT INTO menu(menu_key,restaurant_id,name,status) VALUES (?,?,'Synthetic menu','PUBLISHED') RETURNING id",Long.class,key,r);
        long p=jdbc.queryForObject("INSERT INTO product(product_key,restaurant_id,name,status) VALUES (?,?,?,'ACTIVE') RETURNING id",Long.class,key,r,name);
        return jdbc.queryForObject("INSERT INTO menu_item(menu_id,product_id,restaurant_id,price,spice_level) VALUES (?,?,?,?::numeric,2) RETURNING id",Long.class,m,p,r,price);
    }
    protected void verify(long offer,OfferEvidence.Claim... claims){evidence.recordVerified(offer,evidence.fingerprint(offer),new OfferEvidence(List.of("pui"),"partial","staff","Synthetic fixture",Instant.parse("2026-01-01T00:00:00Z"),List.of(claims)));}
    protected ResultActions postJson(String path,String body,Client c) throws Exception {
        var request=post(path).header("Origin",ORIGIN).header("X-FF-Client","1").contentType("application/json").content(body);
        if(c!=null)request.cookie(c.cookie()).header("X-FF-CSRF",c.csrf());return mvc.perform(request);
    }
    protected void fixture(String name,MvcResult result)throws Exception{
        Files.createDirectories(Path.of("target/mvp-contract"));Files.writeString(Path.of("target/mvp-contract/"+name+".json"),result.getResponse().getContentAsString());
    }
    @AfterEach void cleanupMvp(){for(String id:sessions)jdbc.update("DELETE FROM anonymous_session WHERE id=?::uuid",id);for(long id:restaurants)jdbc.update("DELETE FROM restaurant WHERE id=?",id);}
}
