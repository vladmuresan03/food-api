package com.foodfinder.personal;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

/** Ranking only, never a substitute for hard restrictions. not_tried contributes no vote. */
@Service
public class PersonalRanking {
    private final JdbcTemplate jdbc;private final ObjectMapper mapper;
    public PersonalRanking(JdbcTemplate jdbc,ObjectMapper mapper){this.jdbc=jdbc;this.mapper=mapper;}
    public Map<String,Integer> dimensions(UUID owner){
        var result=new HashMap<String,Integer>();if(owner==null)return result;
        var rows=jdbc.queryForList("SELECT summary::text FROM calibration_session WHERE owner_session_id=? AND state='completed' ORDER BY completed_at DESC,id DESC LIMIT 1",owner);
        if(!rows.isEmpty())for(var dim:mapper.readTree(rows.getFirst().get("summary").toString()).path("dimensions"))result.put(dim.path("code").asText(),dim.path("value").asInt());
        for(var row:jdbc.queryForList("SELECT code,value FROM taste_correction WHERE owner_session_id=?",owner))result.put((String)row.get("code"),(Integer)row.get("value"));
        return result;
    }
    public int vote(UUID owner,String offer,String fingerprint){
        if(owner==null)return 0;
        Integer score=jdbc.queryForObject("""
            SELECT COALESCE(SUM(CASE i.answer WHEN 'like' THEN 1 WHEN 'dislike' THEN -1 ELSE 0 END),0)::integer
            FROM calibration_item i JOIN calibration_session c ON c.id=i.calibration_id
            WHERE c.owner_session_id=? AND c.state='completed' AND i.offer_key=? AND i.recipe_fingerprint=?
            """,Integer.class,owner,offer,fingerprint);
        Integer feedback=jdbc.queryForObject("SELECT COALESCE(SUM(CASE type WHEN 'liked' THEN 1 WHEN 'disliked' THEN -1 ELSE 0 END),0)::integer FROM feedback_event WHERE owner_session_id=? AND offer_key=? AND recipe_fingerprint=?",Integer.class,owner,offer,fingerprint);
        return Math.max(-3,Math.min(3,(score==null?0:score)+(feedback==null?0:feedback)));
    }
}
