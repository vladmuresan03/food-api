package com.foodfinder.personal;

import com.foodfinder.catalogv1.CatalogController;
import com.foodfinder.restrictions.OfferEvidenceStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import static com.foodfinder.personal.Input.*;

@Service @Transactional
public class SavesFeedbackService {
    private final JdbcTemplate jdbc;private final ObjectMapper mapper;private final CatalogController catalog;
    private final OfferEvidenceStore evidence;private final Clock clock;private final Duration retention;private final int maxSaves;
    public SavesFeedbackService(JdbcTemplate jdbc,ObjectMapper mapper,CatalogController catalog,OfferEvidenceStore evidence,Clock clock,
            @Value("${foodfinder.feedback.idempotency-ttl:24h}") Duration retention,@Value("${foodfinder.personal.max-saves:100}") int maxSaves){
        this.jdbc=jdbc;this.mapper=mapper;this.catalog=catalog;this.evidence=evidence;this.clock=clock;this.retention=retention;this.maxSaves=maxSaves;
        if(retention.isNegative()||retention.isZero()||maxSaves<1||maxSaves>10000)throw new IllegalArgumentException("Invalid personal storage limits");
    }
    private void lock(AnonymousSessions.Session owner){
        if(jdbc.queryForList("SELECT id FROM anonymous_session WHERE id=? AND expires_at>? FOR UPDATE",owner.id(),Timestamp.from(clock.instant())).isEmpty())throw PersonalError.noSession();
    }
    private Map<String,Object> current(String key){
        offerId(key);try{return object(catalog.offer(key,Map.of()),"offer");}catch(NoSuchElementException e){throw missing();}
    }
    private Map<String,Object> summary(Map<String,Object> detail){
        var result=new LinkedHashMap<String,Object>();
        for(String key:List.of("offer_id","dish_id","dish_name","restaurant_name","location_id","neighborhood_name","price_lei","portion_g","includes","availability","open_now","image_url","lat","lng","walk","allergen_flags","unverified_allergens","reasons"))result.put(key,detail.get(key));
        return result;
    }
    public Object save(AnonymousSessions.Session owner,String key){
        offerId(key);lock(owner);
        var old=jdbc.queryForList("SELECT saved_at FROM saved_offer WHERE owner_session_id=? AND offer_key=?",owner.id(),key);
        if(!old.isEmpty())return fields("offer_id",key,"saved",true,"saved_at",((Timestamp)old.getFirst().get("saved_at")).toInstant().toString());
        if(jdbc.queryForObject("SELECT count(*) FROM saved_offer WHERE owner_session_id=?",Integer.class,owner.id())>=maxSaves)throw PersonalError.validation("max_saves");
        var offer=current(key);Instant now=clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        jdbc.update("INSERT INTO saved_offer(owner_session_id,offer_key,saved_at,snapshot) VALUES (?,?,?,?::jsonb)",owner.id(),key,Timestamp.from(now),mapper.writeValueAsString(summary(offer)));
        return fields("offer_id",key,"saved",true,"saved_at",now.toString());
    }
    public Object delete(AnonymousSessions.Session owner,String key){offerId(key);lock(owner);jdbc.update("DELETE FROM saved_offer WHERE owner_session_id=? AND offer_key=?",owner.id(),key);return fields("offer_id",key,"saved",false);}
    public Object list(AnonymousSessions.Session owner){
        var rows=jdbc.queryForList("SELECT * FROM saved_offer WHERE owner_session_id=? ORDER BY saved_at DESC,offer_key",owner.id());
        var results=new ArrayList<Object>();
        for(var row:rows){
            AnonymousSessions.requireOwner(owner,(UUID)row.get("owner_session_id"));Map<String,Object> offer;String state="current";
            try{offer=summary(current((String)row.get("offer_key")));}
            catch(PersonalError error){
                if(error.status!=404)throw error;
                state="withdrawn";offer=object(mapper.readValue(row.get("snapshot").toString(),Map.class),"snapshot");
                for(String key:List.of("price_lei","open_now","image_url","lat","lng","walk"))offer.put(key,null);
                offer.put("availability","unknown");offer.put("allergen_flags",List.of());offer.put("unverified_allergens",List.of());offer.put("reasons",List.of());
            }
            results.add(fields("saved_at",((Timestamp)row.get("saved_at")).toInstant().toString(),"offer",offer,"catalog_status",state));
        }
        return fields("state",results.isEmpty()?"empty":"ok","total",results.size(),"results",results);
    }
    public Object feedback(AnonymousSessions.Session owner,String key,Map<String,Object> body){
        if(key==null||!key.matches("[A-Za-z0-9._:-]{8,128}"))throw PersonalError.validation("Idempotency-Key");
        keys(body,"offer_id","type","occurred_at");String offerKey=text(body.get("offer_id"),"offer_id",64);offerId(offerKey);
        String type=choice(body.get("type"),"type","liked","disliked","chosen","eaten");Instant occurred=null;
        if(body.get("occurred_at")!=null)try{occurred=Instant.parse(text(body.get("occurred_at"),"occurred_at",64));}catch(DateTimeParseException e){throw PersonalError.validation("occurred_at");}
        if(occurred!=null && occurred.isAfter(clock.instant()))throw PersonalError.validation("occurred_at");
        var normalized=fields("offer_id",offerKey,"type",type,"occurred_at",occurred==null?null:occurred.toString());
        String hash=AnonymousSessions.hash(mapper.writeValueAsString(normalized));lock(owner);
        var existing=jdbc.queryForList("SELECT payload_hash,response FROM feedback_idempotency WHERE owner_session_id=? AND idempotency_key=? AND expires_at>?",owner.id(),key,Timestamp.from(clock.instant()));
        if(!existing.isEmpty()){
            var row=existing.getFirst();if(!hash.equals(row.get("payload_hash")))throw new PersonalError(409,"idempotency_conflict","Cheia a fost deja folosită pentru alt feedback.","Idempotency-Key");
            var result=object(mapper.readValue(row.get("response").toString(),Map.class),"response");result.put("duplicate",true);return result;
        }
        current(offerKey);String fingerprint=evidence.presentationFingerprint(offerId(offerKey));Instant now=clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);UUID id=UUID.randomUUID();
        var response=fields("feedback_id",id.toString(),"offer_id",offerKey,"type",type,"recorded_at",now.toString(),"duplicate",false);
        jdbc.update("INSERT INTO feedback_event(id,owner_session_id,offer_key,recipe_fingerprint,type,occurred_at,recorded_at) VALUES (?,?,?,?,?,?,?)",id,owner.id(),offerKey,fingerprint,type,occurred==null?null:Timestamp.from(occurred),Timestamp.from(now));
        jdbc.update("INSERT INTO feedback_idempotency(owner_session_id,idempotency_key,payload_hash,response,expires_at) VALUES (?,?,?,?::jsonb,?) ON CONFLICT(owner_session_id,idempotency_key) DO UPDATE SET payload_hash=EXCLUDED.payload_hash,response=EXCLUDED.response,expires_at=EXCLUDED.expires_at",owner.id(),key,hash,mapper.writeValueAsString(response),Timestamp.from(now.plus(retention)));
        return response;
    }
}
