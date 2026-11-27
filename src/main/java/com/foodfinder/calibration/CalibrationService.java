package com.foodfinder.calibration;

import com.foodfinder.personal.*;
import com.foodfinder.discovery.*;
import com.foodfinder.restrictions.OfferEvidenceStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static com.foodfinder.personal.Input.*;

@Service @Transactional
public class CalibrationService {
    private final JdbcTemplate jdbc;private final ObjectMapper mapper;private final PreferencesStore preferences;
    private final DiscoveryService discovery;private final OfferEvidenceStore evidence;private final Clock clock;
    private final int itemLimit;private final Duration ttl;
    public CalibrationService(JdbcTemplate jdbc,ObjectMapper mapper,PreferencesStore preferences,DiscoveryService discovery,
            OfferEvidenceStore evidence,Clock clock,@Value("${foodfinder.calibration.item-limit:8}") int itemLimit,
            @Value("${foodfinder.calibration.ttl:24h}") Duration ttl){
        this.jdbc=jdbc;this.mapper=mapper;this.preferences=preferences;this.discovery=discovery;this.evidence=evidence;this.clock=clock;this.itemLimit=itemLimit;this.ttl=ttl;
        if(itemLimit<1||itemLimit>8||ttl.isNegative()||ttl.isZero())throw new IllegalArgumentException("Invalid calibration defaults");
    }
    private void ownerLock(AnonymousSessions.Session owner){
        if(jdbc.queryForList("SELECT id FROM anonymous_session WHERE id=? AND expires_at>? FOR UPDATE",owner.id(),Timestamp.from(clock.instant())).isEmpty())throw PersonalError.noSession();
    }
    private Map<String,Object> row(UUID id,AnonymousSessions.Session owner,boolean lock){
        var rows=jdbc.queryForList("SELECT * FROM calibration_session WHERE id=? AND owner_session_id=?"+(lock?" FOR UPDATE":""),id,owner.id());
        if(rows.isEmpty())throw missing();var row=rows.getFirst();AnonymousSessions.requireOwner(owner,(UUID)row.get("owner_session_id"));return row;
    }
    private Map<String,Object> json(Object value){return object(mapper.readValue(value.toString(),Map.class),"snapshot");}
    private List<Map<String,Object>> items(UUID id){return jdbc.queryForList("SELECT * FROM calibration_item WHERE calibration_id=? ORDER BY position",id);}
    private void active(Map<String,Object> row,AnonymousSessions.Session owner){
        if(!"in_progress".equals(row.get("state")))throw new PersonalError(409,"calibration_completed","Calibrarea nu mai este activă.",null);
        if(!((Timestamp)row.get("expires_at")).toInstant().isAfter(clock.instant()))throw new PersonalError(410,"session_expired","Calibrarea a expirat.",null);
        if(!json(row.get("profile_snapshot")).equals(json(mapper.writeValueAsString(preferences.read(owner).preferences()))))
            throw new PersonalError(409,"calibration_preferences_changed","Preferințele s-au schimbat. Reîncepe calibrarea.",null);
    }
    public Object start(AnonymousSessions.Session owner,Map<String,Object> input){
        keys(input,"mode");String mode=choice(input.getOrDefault("mode","resume_or_start"),"mode","resume_or_start","restart","recalibrate");ownerLock(owner);
        jdbc.update("UPDATE calibration_session SET state='expired' WHERE owner_session_id=? AND state='in_progress' AND expires_at<=?",owner.id(),Timestamp.from(clock.instant()));
        var existing=jdbc.queryForList("SELECT id FROM calibration_session WHERE owner_session_id=? AND state='in_progress'",owner.id());
        if(mode.equals("resume_or_start")&&!existing.isEmpty())return get(owner,existing.getFirst().get("id").toString());
        Preferences profile=preferences.read(owner).preferences();
        var context=new DiscoveryService.Context(null,null,null,List.of());
        var eligible=discovery.eligible(profile,Map.of(),"strict",context);
        var chosen=DiscoveryService.diverse(eligible,itemLimit);
        if(chosen.isEmpty())throw new PersonalError(422,"no_eligible_items","Nu există preparate eligibile pentru restricțiile alese.",null);
        int unrestricted=DiscoveryService.diverse(discovery.eligible(Preferences.defaults(),Map.of(),"strict",context),itemLimit).size();
        jdbc.update("UPDATE calibration_session SET state='abandoned' WHERE owner_session_id=? AND state='in_progress'",owner.id());
        UUID id=UUID.randomUUID();Instant now=clock.instant();
        jdbc.update("INSERT INTO calibration_session(id,owner_session_id,state,created_at,expires_at,profile_snapshot,reduced_by_restrictions) VALUES (?,?,'in_progress',?,?,?::jsonb,?)",
            id,owner.id(),Timestamp.from(now),Timestamp.from(now.plus(ttl)),mapper.writeValueAsString(profile),chosen.size()<unrestricted);
        for(int index=0;index<chosen.size();index++){
            var offer=chosen.get(index);String offerKey=(String)offer.get("offer_id");var recipe=object(offer.get("recipe"),"recipe");
            var snapshot=fields("index",index,"dish_id",offer.get("dish_id"),"reference_offer_id",offerKey,"dish_name",offer.get("dish_name"),
                "restaurant_name",offer.get("restaurant_name"),"image_url",offer.get("image_url"),"ingredients",recipe.get("ingredients"),"spice_level",recipe.get("spice_level"));
            jdbc.update("INSERT INTO calibration_item(calibration_id,position,offer_key,recipe_fingerprint,snapshot) VALUES (?,?,?,?,?::jsonb)",id,index,offerKey,evidence.presentationFingerprint(offerId(offerKey)),mapper.writeValueAsString(snapshot));
        }
        return get(owner,id.toString());
    }
    public Object get(AnonymousSessions.Session owner,String key){
        UUID id=uuid(key);var row=row(id,owner,false);
        if("expired".equals(row.get("state")))throw new PersonalError(410,"session_expired","Calibrarea a expirat.",null);
        if("in_progress".equals(row.get("state")))active(row,owner);
        var items=items(id);List<Object> result=new ArrayList<>();
        for(var item:items){var snapshot=json(item.get("snapshot"));snapshot.put("answer",item.get("answer"));result.add(snapshot);}
        return fields("session_id",id.toString(),"state",row.get("state"),"item_count",items.size(),"answered_count",answered(items),
            "reduced_by_restrictions",row.get("reduced_by_restrictions"),"current_index",next(items),"created_at",((Timestamp)row.get("created_at")).toInstant().toString(),
            "completed_at",row.get("completed_at")==null?null:((Timestamp)row.get("completed_at")).toInstant().toString(),"items",result);
    }
    public Object answer(AnonymousSessions.Session owner,String key,String offerKey,String answer){
        UUID id=uuid(key);var row=row(id,owner,true);active(row,owner);
        if(answer!=null)choice(answer,"answer","like","dislike","not_tried");
        var item=items(id).stream().filter(i->i.get("offer_key").equals(offerKey)).findFirst().orElseThrow(Input::missing);
        if(answer!=null){
            try{if(!item.get("recipe_fingerprint").equals(evidence.presentationFingerprint(offerId(offerKey))))throw new NoSuchElementException();}
            catch(NoSuchElementException e){throw new PersonalError(409,"offer_changed","Rețeta prezentată nu mai este actuală. Reîncepe calibrarea.",null);}
        }
        jdbc.update("UPDATE calibration_item SET answer=? WHERE calibration_id=? AND offer_key=?",answer,id,offerKey);
        var items=items(id);return fields("session_id",id.toString(),"state","in_progress","offer_id",offerKey,"answer",answer,"answered_count",answered(items),"item_count",items.size(),"next_index",next(items));
    }
    private int answered(List<Map<String,Object>> items){return (int)items.stream().filter(i->i.get("answer")!=null).count();}
    private int next(List<Map<String,Object>> items){return items.stream().filter(i->i.get("answer")==null).map(i->(Integer)i.get("position")).findFirst().orElse(items.size());}
    public Object complete(AnonymousSessions.Session owner,String key){
        UUID id=uuid(key);var row=row(id,owner,true);
        if("completed".equals(row.get("state")))return json(row.get("summary"));
        active(row,owner);var items=items(id);if(answered(items)==0)throw new PersonalError(422,"no_answers","Răspunde la cel puțin un preparat.",null);
        int liked=0,disliked=0,notTried=0;List<Integer> spiceLikes=new ArrayList<>();
        for(var item:items){
            if("like".equals(item.get("answer"))){liked++;Object spice=json(item.get("snapshot")).get("spice_level");if(spice instanceof Number n)spiceLikes.add(n.intValue());}
            else if("dislike".equals(item.get("answer")))disliked++;else if("not_tried".equals(item.get("answer")))notTried++;
        }
        List<Object> dimensions=new ArrayList<>(),observations=new ArrayList<>();
        if(!spiceLikes.isEmpty()){
            int value=Math.max(1,Math.min(5,(int)Math.round(spiceLikes.stream().mapToInt(i->i).average().orElse(0))));
            dimensions.add(dimension("spice",value,false));observations.add(fields("code","spice","text","Nivelul de picant al preparatelor apreciate este un indiciu, nu o certitudine.","based_on_answers",spiceLikes.size(),"correctable",true));
        }
        String now=clock.instant().toString();
        var summary=fields("session_id",id.toString(),"state","completed","completed_at",now,"answered_count",answered(items),"liked_count",liked,"disliked_count",disliked,"not_tried_count",notTried,
            "headline",liked+disliked==0?"Nu avem încă semnale despre gusturi.":"Am păstrat răspunsurile tale.","observations",observations,"dimensions",dimensions,"cuisine_ranking",List.of());
        jdbc.update("UPDATE calibration_session SET state='completed',completed_at=?,summary=?::jsonb WHERE id=?",Timestamp.from(clock.instant()),mapper.writeValueAsString(summary),id);return summary;
    }
    public static Map<String,Object> dimension(String code,int value,boolean corrected){
        String label=switch(code){case "spice"->"Picant";case "richness"->"Consistență";default->"Explorare";};
        return fields("code",code,"label",label,"value",value,"value_label",Integer.toString(value),"corrected",corrected);
    }
    public Object taste(AnonymousSessions.Session owner){
        var latest=jdbc.queryForList("SELECT summary,completed_at FROM calibration_session WHERE owner_session_id=? AND state='completed' ORDER BY completed_at DESC,id DESC LIMIT 1",owner.id());
        Map<String,Object> dimensions=new LinkedHashMap<>();int signals=0;String updated=null;
        if(!latest.isEmpty()){
            var summary=json(latest.getFirst().get("summary"));signals=((Number)summary.get("liked_count")).intValue()+((Number)summary.get("disliked_count")).intValue();
            for(Object d:(List<?>)summary.get("dimensions")){var dim=object(d,"dimension");dimensions.put((String)dim.get("code"),dim);}
            updated=summary.get("completed_at").toString();
        }
        var corrections=jdbc.queryForList("SELECT code,value,updated_at FROM taste_correction WHERE owner_session_id=? ORDER BY code",owner.id());
        for(var correction:corrections){dimensions.put((String)correction.get("code"),dimension((String)correction.get("code"),(Integer)correction.get("value"),true));
            String time=((Timestamp)correction.get("updated_at")).toInstant().toString();if(updated==null||Instant.parse(time).isAfter(Instant.parse(updated)))updated=time;
        }
        return fields("has_signals",signals>0,"based_on_answers",signals,"dimensions",new ArrayList<>(dimensions.values()),"cuisine_ranking",List.of(),"updated_at",updated);
    }
    public Object correct(AnonymousSessions.Session owner,Map<String,Object> body){
        keys(body,"dimensions");if(!(body.get("dimensions") instanceof List<?> list)||list.isEmpty()||list.size()>3)throw PersonalError.validation("dimensions");
        ownerLock(owner);Set<String> seen=new HashSet<>();
        for(Object value:list){var dim=object(value,"dimensions");keys(dim,"code","value");String code=choice(dim.get("code"),"code","spice","richness","exploration");
            int score=integer(dim.get("value"),"value",1,5);if(!seen.add(code))throw PersonalError.validation("dimensions");
            jdbc.update("INSERT INTO taste_correction(owner_session_id,code,value,updated_at) VALUES (?,?,?,?) ON CONFLICT(owner_session_id,code) DO UPDATE SET value=EXCLUDED.value,updated_at=EXCLUDED.updated_at WHERE taste_correction.value IS DISTINCT FROM EXCLUDED.value",owner.id(),code,score,Timestamp.from(clock.instant()));
        }
        return taste(owner);
    }
}
