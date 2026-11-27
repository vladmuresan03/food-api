package com.foodfinder.mvp;

import com.foodfinder.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@IntegrationTest @AutoConfigureMockMvc
@TestPropertySource(properties="foodfinder.personal.allowed-origins=https://food.treloc.com")
class CalibrationTest extends MvpFixtures {
    String start(Client c)throws Exception{
        var result=postJson("/v1/calibration/sessions","{}",c).andExpect(status().isOk()).andReturn();fixture("calibration-start",result);
        return mapper.readTree(result.getResponse().getContentAsString()).path("session_id").asText();
    }
    @Test void lifecyclePersistsIsOwnedAndCompleteIsIdempotent()throws Exception{
        long id=offer("pui","25.00");Client a=client(),b=client();String calibration=start(a);
        assertEquals(calibration,start(a));
        mvc.perform(get("/v1/calibration/sessions/"+calibration).cookie(b.cookie())).andExpect(status().isNotFound());
        fixture("calibration-get",mvc.perform(get("/v1/calibration/sessions/"+calibration).cookie(a.cookie())).andExpect(status().isOk()).andReturn());
        postJson("/v1/calibration/sessions/"+calibration+"/complete","{}",a).andExpect(status().isUnprocessableEntity());
        var answer=mvc.perform(put("/v1/calibration/sessions/"+calibration+"/answers/of_"+id).cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf())
            .contentType("application/json").content("{\"answer\":\"like\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.answered_count").value(1)).andReturn();fixture("calibration-answer",answer);
        var deleted=mvc.perform(delete("/v1/calibration/sessions/"+calibration+"/answers/of_"+id).cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.answered_count").value(0)).andReturn();fixture("calibration-delete",deleted);
        mvc.perform(put("/v1/calibration/sessions/"+calibration+"/answers/of_"+id).cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf()).contentType("application/json").content("{\"answer\":\"like\"}"));
        var completed=postJson("/v1/calibration/sessions/"+calibration+"/complete","{}",a).andExpect(status().isOk()).andReturn();fixture("calibration-complete",completed);
        var duplicate=postJson("/v1/calibration/sessions/"+calibration+"/complete","{}",a).andExpect(status().isOk()).andReturn();
        assertEquals(mapper.readTree(completed.getResponse().getContentAsString()),mapper.readTree(duplicate.getResponse().getContentAsString()));
        fixture("taste-get",mvc.perform(get("/v1/me/taste").cookie(a.cookie())).andExpect(jsonPath("$.has_signals").value(true)).andReturn());
        fixture("taste-patch",mvc.perform(patch("/v1/me/taste").cookie(a.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",a.csrf()).contentType("application/json")
            .content("{\"dimensions\":[{\"code\":\"spice\",\"value\":5}]}")).andExpect(jsonPath("$.dimensions[0].corrected").value(true)).andReturn());
        postJson("/v1/session","{}",a).andExpect(jsonPath("$.has_completed_calibration").value(true));
        mvc.perform(get("/v1/me/taste").cookie(b.cookie())).andExpect(jsonPath("$.has_signals").value(false));
    }
    @Test void notTriedProducesNoTasteSignalAndRestartAbandonsPrevious()throws Exception{
        long id=offer("pui","25.00");Client c=client();String old=start(c);
        var result=postJson("/v1/calibration/sessions","{\"mode\":\"restart\"}",c).andExpect(status().isOk()).andReturn();String now=mapper.readTree(result.getResponse().getContentAsString()).path("session_id").asText();assertNotEquals(old,now);
        mvc.perform(get("/v1/calibration/sessions/"+old).cookie(c.cookie())).andExpect(jsonPath("$.state").value("abandoned"));
        mvc.perform(put("/v1/calibration/sessions/"+now+"/answers/of_"+id).cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json").content("{\"answer\":\"not_tried\"}"));
        postJson("/v1/calibration/sessions/"+now+"/complete","{}",c).andExpect(jsonPath("$.not_tried_count").value(1)).andExpect(jsonPath("$.dimensions").isEmpty());
        mvc.perform(get("/v1/me/taste").cookie(c.cookie())).andExpect(jsonPath("$.has_signals").value(false)).andExpect(jsonPath("$.based_on_answers").value(0));
    }
    @Test void recipeChangeAndExpiryCannotAcceptStaleAnswers()throws Exception{
        long id=offer("pui","25.00");Client c=client();String calibration=start(c);
        jdbc.update("UPDATE menu_item SET spice_level=1 WHERE id=?",id);
        mvc.perform(put("/v1/calibration/sessions/"+calibration+"/answers/of_"+id).cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json").content("{\"answer\":\"like\"}"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("offer_changed"));
        jdbc.update("UPDATE calibration_session SET created_at=now()-interval '2 days',expires_at=now()-interval '1 day' WHERE id=?::uuid",calibration);
        mvc.perform(get("/v1/calibration/sessions/"+calibration).cookie(c.cookie())).andExpect(status().isGone());
    }
    @Test void stricterProfileRequiresRestartAndNeverRelaxesToFillCalibration()throws Exception{
        offer("pui","25.00");Client c=client();String calibration=start(c);
        mvc.perform(put("/v1/me/preferences").cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json").content("{\"diet\":\"vegan\"}"));
        mvc.perform(get("/v1/calibration/sessions/"+calibration).cookie(c.cookie())).andExpect(status().isConflict());
        postJson("/v1/calibration/sessions","{\"mode\":\"restart\"}",c).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("no_eligible_items"));
    }
    @Test void changingVerifiedDeclarationsAlsoInvalidatesPresentedRecipe()throws Exception{
        long id=offer("pui","25.00");Client c=client();String calibration=start(c);
        verify(id,new com.foodfinder.restrictions.OfferEvidence.Claim("allergen","gluten","present"));
        mvc.perform(put("/v1/calibration/sessions/"+calibration+"/answers/of_"+id).cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json").content("{\"answer\":\"like\"}"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("offer_changed"));
    }
    @Test void concurrentCompletionReturnsOneImmutableSummary()throws Exception{
        long id=offer("pui","25.00");Client c=client();String calibration=start(c);
        mvc.perform(put("/v1/calibration/sessions/"+calibration+"/answers/of_"+id).cookie(c.cookie()).header("Origin",ORIGIN).header("X-FF-CSRF",c.csrf()).contentType("application/json").content("{\"answer\":\"like\"}"));
        try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var a=executor.submit(()->postJson("/v1/calibration/sessions/"+calibration+"/complete","{}",c).andExpect(status().isOk()).andReturn());
            var b=executor.submit(()->postJson("/v1/calibration/sessions/"+calibration+"/complete","{}",c).andExpect(status().isOk()).andReturn());
            assertEquals(mapper.readTree(a.get(20,java.util.concurrent.TimeUnit.SECONDS).getResponse().getContentAsString()),mapper.readTree(b.get(20,java.util.concurrent.TimeUnit.SECONDS).getResponse().getContentAsString()));
        }
    }
}
