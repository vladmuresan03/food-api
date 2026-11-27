package com.foodfinder.mvp;

import com.foodfinder.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@IntegrationTest @AutoConfigureMockMvc
@TestPropertySource(properties="foodfinder.personal.allowed-origins=https://food.treloc.com")
class SavesFeedbackTest extends MvpFixtures {
    ResultActions feedback(Client c,String key,String body)throws Exception{
        var request=post("/v1/me/feedback").cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json").content(body);
        if(key!=null)request.header("Idempotency-Key",key);return mvc.perform(request);
    }
    @Test void savesAreIdempotentOwnedAndWithdrawnOffersStayClearlyHistorical()throws Exception{
        long id=offer("pui","42.50");Client a=client(),b=client();
        var put=mvc.perform(put("/v1/me/saves/of_"+id).cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf())).andExpect(status().isOk()).andReturn();fixture("saves-put",put);
        var repeated=mvc.perform(put("/v1/me/saves/of_"+id).cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf())).andExpect(status().isOk()).andReturn();
        assertEquals(mapper.readTree(put.getResponse().getContentAsString()),mapper.readTree(repeated.getResponse().getContentAsString()));
        fixture("saves-list",mvc.perform(get("/v1/me/saves").cookie(a.cookie())).andExpect(jsonPath("$.results[0].catalog_status").value("current")).andReturn());
        mvc.perform(get("/v1/me/saves").cookie(b.cookie())).andExpect(jsonPath("$.results").isEmpty());
        jdbc.update("DELETE FROM menu_item WHERE id=?",id);
        mvc.perform(get("/v1/me/saves").cookie(a.cookie())).andExpect(jsonPath("$.results[0].catalog_status").value("withdrawn"))
            .andExpect(jsonPath("$.results[0].offer.price_lei").isEmpty()).andExpect(jsonPath("$.results[0].offer.allergen_flags").isEmpty());
        fixture("saves-delete",mvc.perform(delete("/v1/me/saves/of_"+id).cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf())).andExpect(status().isOk()).andReturn());
        mvc.perform(delete("/v1/me/saves/of_"+id).cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf())).andExpect(status().isOk());
    }
    @Test void feedbackRequiresKeyAndReplaysOriginalAcrossDeletion()throws Exception{
        long id=offer("pui","20.00");Client a=client();String body="{\"offer_id\":\"of_"+id+"\",\"type\":\"liked\"}";
        feedback(a,null,body).andExpect(status().isUnprocessableEntity());
        var first=feedback(a,"test-key-0001",body).andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(false)).andReturn();fixture("feedback",first);
        String feedbackId=mapper.readTree(first.getResponse().getContentAsString()).path("feedback_id").asText();
        jdbc.update("DELETE FROM menu_item WHERE id=?",id);
        feedback(a,"test-key-0001",body).andExpect(status().isOk()).andExpect(jsonPath("$.feedback_id").value(feedbackId)).andExpect(jsonPath("$.duplicate").value(true));
        feedback(a,"test-key-0001",body.replace("liked","disliked")).andExpect(status().isConflict());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM feedback_event WHERE owner_session_id=?::uuid",Integer.class,a.id()));
    }
    @Test void concurrentRetriesAreOneEventAndKeysAreOwnerScoped()throws Exception{
        long id=offer("pui","20.00");Client a=client(),b=client();String body="{\"offer_id\":\"of_"+id+"\",\"type\":\"eaten\"}";
        try(var executor=Executors.newFixedThreadPool(2)){
            var first=executor.submit(()->feedback(a,"same-key-0001",body).andExpect(status().isOk()).andReturn());
            var second=executor.submit(()->feedback(a,"same-key-0001",body).andExpect(status().isOk()).andReturn());
            var x=mapper.readTree(first.get(20,TimeUnit.SECONDS).getResponse().getContentAsString());var y=mapper.readTree(second.get(20,TimeUnit.SECONDS).getResponse().getContentAsString());
            assertEquals(x.path("feedback_id"),y.path("feedback_id"));assertNotEquals(x.path("duplicate"),y.path("duplicate"));
        }
        feedback(b,"same-key-0001",body).andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(false));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM feedback_event WHERE owner_session_id=?::uuid",Integer.class,a.id()));
    }
    @Test void expiredIdempotencyKeyCanCreateNewEventAndPrivateWritesRequireCsrf()throws Exception{
        long id=offer("pui","20.00");Client c=client();String body="{\"offer_id\":\"of_"+id+"\",\"type\":\"chosen\"}";
        feedback(c,"expired-key-1",body).andExpect(status().isOk());
        jdbc.update("UPDATE feedback_idempotency SET expires_at=now()-interval '1 day' WHERE owner_session_id=?::uuid",c.id());
        feedback(c,"expired-key-1",body).andExpect(jsonPath("$.duplicate").value(false));
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM feedback_event WHERE owner_session_id=?::uuid",Integer.class,c.id()));
        mvc.perform(put("/v1/me/saves/of_"+id).cookie(c.cookie()).header("Origin",ORIGIN)).andExpect(status().isForbidden());
        mvc.perform(post("/v1/me/feedback").cookie(c.cookie()).header("Origin",ORIGIN).header("Idempotency-Key","valid-key-1").contentType("application/json").content(body)).andExpect(status().isForbidden());
    }
    @Test void likedFeedbackRanksAnOfferButCannotOverrideDietaryRestrictions()throws Exception{
        long a=offer("first","20.00"),b=offer("second","30.00");Client c=client();
        feedback(c,"ranking-key-1","{\"offer_id\":\"of_"+b+"\",\"type\":\"liked\"}").andExpect(status().isOk());
        postJson("/v1/recommendations","{\"context\":{},\"limit\":1}",c).andExpect(jsonPath("$.results[0].offer_id").value("of_"+b));
        mvc.perform(put("/v1/me/preferences").cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json").content("{\"diet\":\"vegan\"}"));
        postJson("/v1/recommendations","{\"context\":{}}",c).andExpect(jsonPath("$.results").isEmpty());
    }
}
