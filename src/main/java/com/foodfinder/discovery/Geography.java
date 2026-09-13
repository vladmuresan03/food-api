package com.foodfinder.discovery;

import com.foodfinder.personal.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.util.*;
import static com.foodfinder.personal.Input.*;

@Service
public class Geography {
    public record Origin(double lat,double lng,String neighborhood) {}
    private final JdbcTemplate jdbc;private final WalkingRouter router;private final Clock clock;
    public Geography(JdbcTemplate jdbc,WalkingRouter router,Clock clock){this.jdbc=jdbc;this.router=router;this.clock=clock;}
    public List<Map<String,Object>> neighborhoods(){return jdbc.queryForList("SELECT id,name,lat,lng FROM verified_neighborhood ORDER BY id");}
    public Map<String,Object> neighborhood(long restaurant){
        return jdbc.queryForList("SELECT n.id,n.name FROM verified_neighborhood n JOIN restaurant_neighborhood r ON r.neighborhood_id=n.id WHERE r.restaurant_id=?",restaurant)
            .stream().findFirst().orElse(Map.of());
    }
    public Origin origin(Object value){
        if(value==null)return null;
        var map=object(value,"context.origin");String type=text(map.get("type"),"context.origin.type",30);
        if(type.equals("coordinates")){
            keys(map,"type","lat","lng");return new Origin(coordinate(map.get("lat"),"lat",90),coordinate(map.get("lng"),"lng",180),null);
        }
        if(type.equals("neighborhood")){
            keys(map,"type","neighborhood_id");String id=text(map.get("neighborhood_id"),"neighborhood_id",64);
            var rows=jdbc.queryForList("SELECT lat,lng FROM verified_neighborhood WHERE id=?",id);
            if(rows.isEmpty())throw PersonalError.validation("context.origin.neighborhood_id");
            return new Origin(((Number)rows.getFirst().get("lat")).doubleValue(),((Number)rows.getFirst().get("lng")).doubleValue(),id);
        }
        throw PersonalError.validation("context.origin.type");
    }
    private double coordinate(Object value,String field,int bound){
        if(!(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || Math.abs(n.doubleValue())>bound)throw PersonalError.validation(field);
        return n.doubleValue();
    }
    public Map<String,Object> walk(Origin origin,Object latitude,Object longitude,Integer max){
        if(origin==null)return null;
        Integer minutes=null,meters=null;
        if(latitude instanceof Number lat && longitude instanceof Number lng){
            double dLat=Math.toRadians(lat.doubleValue()-origin.lat()),dLng=Math.toRadians(lng.doubleValue()-origin.lng());
            double a=Math.pow(Math.sin(dLat/2),2)+Math.cos(Math.toRadians(origin.lat()))*Math.cos(Math.toRadians(lat.doubleValue()))*Math.pow(Math.sin(dLng/2),2);
            meters=(int)Math.round(6371000*2*Math.asin(Math.sqrt(Math.min(1,a))));
            minutes=router.minutes(origin.lat(),origin.lng(),lat.doubleValue(),lng.doubleValue());
        }
        return fields("min",minutes,"status",minutes==null?"unavailable":"routed","straight_line_m",meters,
            "meets_max_walk",minutes==null||max==null?null:minutes<=max,"computed_at",clock.instant().toString());
    }
    public Map<String,Object> queryContext(Map<String,String> query){
        var result=new LinkedHashMap<String,Object>();
        for(String key:query.keySet())if(!Set.of("origin_type","lat","lng","neighborhood_id","budget_lei","max_walk_min","moods").contains(key))throw PersonalError.validation(key);
        if(query.containsKey("origin_type")){
            var origin=fields("type",query.get("origin_type"));
            for(String key:List.of("lat","lng","neighborhood_id"))if(query.containsKey(key)){
                try{origin.put(key,key.equals("neighborhood_id")?query.get(key):Double.valueOf(query.get(key)));}catch(NumberFormatException e){throw PersonalError.validation(key);}
            }
            result.put("origin",origin);
        }else if(query.containsKey("lat")||query.containsKey("lng")||query.containsKey("neighborhood_id"))throw PersonalError.validation("origin_type");
        if(query.containsKey("budget_lei"))result.put("budget_lei",query.get("budget_lei"));
        if(query.containsKey("max_walk_min"))try{result.put("max_walk_min",Integer.valueOf(query.get("max_walk_min")));}catch(NumberFormatException e){throw PersonalError.validation("max_walk_min");}
        if(query.containsKey("moods"))result.put("moods",List.of(query.get("moods").split(",")));
        return result;
    }
}
