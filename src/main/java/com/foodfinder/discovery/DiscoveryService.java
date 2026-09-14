package com.foodfinder.discovery;

import com.foodfinder.catalogv1.CatalogController;
import com.foodfinder.personal.*;
import com.foodfinder.restrictions.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;
import static com.foodfinder.personal.Input.*;

@Service
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
public class DiscoveryService {
    public record Context(Geography.Origin origin,String budget,Integer maxWalk,List<String> moods) {}
    private final CatalogController catalog;private final Geography geography;private final StrictOfferFilter strict;
    private final Set<String> pocOfferIds;
    private final OfferEvidenceStore evidence;private final int recommendationLimit;private final PersonalRanking ranking;
    public DiscoveryService(CatalogController catalog,Geography geography,StrictOfferFilter strict,OfferEvidenceStore evidence,PersonalRanking ranking,
                            @Value("${foodfinder.discovery.recommendation-limit:3}") int limit,
                            @Value("${foodfinder.discovery.poc-offer-ids:}") String pocIds){
        this.pocOfferIds=new HashSet<>();
        for(String id:pocIds.split(",")){if(!id.isBlank()){offerId(id.strip());pocOfferIds.add(id.strip());}}
        this.catalog=catalog;this.geography=geography;this.strict=strict;this.evidence=evidence;this.ranking=ranking;
        if(limit<1||limit>3)throw new IllegalArgumentException("recommendation-limit must be 1..3");recommendationLimit=limit;
    }
    public Context context(Map<String,Object> map){
        keys(map,"origin","budget_lei","max_walk_min","moods");
        String budget=map.get("budget_lei")==null?null:money(map.get("budget_lei"),"context.budget_lei").toPlainString();
        Integer max=map.get("max_walk_min")==null?null:integer(map.get("max_walk_min"),"context.max_walk_min",3,45);
        List<String> moods=strings(map.getOrDefault("moods",List.of()),"context.moods",3,30);
        for(String mood:moods)choice(mood,"context.moods","light","hearty","spicy","surprise");
        return new Context(geography.origin(map.get("origin")),budget,max,moods);
    }
    public Map<String,Object> understood(String text){
        var map=new LinkedHashMap<String,Object>();String rest=Preferences.normalize(text==null?"":text);
        var price=Pattern.compile("(?:sub|pana la|până la)\\s+(\\d+(?:[.,]\\d{1,2})?)\\s*(?:lei)?").matcher(rest);
        if(price.find()){map.put("max_price_lei",new BigDecimal(price.group(1).replace(',','.')).setScale(2).toPlainString());rest=price.replaceAll("").strip();}
        if(rest.contains("fara gluten")||rest.contains("fără gluten")){map.put("gluten_free",true);rest=rest.replace("fara gluten","").replace("fără gluten","");}
        for(String diet:List.of("vegetarian","pescatarian","vegan","no_red_meat"))if(Pattern.compile("\\b"+diet+"\\b").matcher(rest).find()){
            map.put("diet",diet);rest=rest.replaceAll("\\b"+diet+"\\b","");break;
        }
        if(rest.contains("fără carne roșie")||rest.contains("fara carne rosie")){map.put("diet","no_red_meat");rest=rest.replace("fără carne roșie","").replace("fara carne rosie","");}
        if(Pattern.compile("\\bpicant\\b").matcher(rest).find()){map.put("spicy",true);rest=rest.replaceAll("\\bpicant\\b","");}
        rest=rest.strip().replaceAll("\\s+"," ");
        if(!rest.isEmpty())map.put("ingredient",rest);return map;
    }
    public Map<String,Object> filters(Map<String,Object> filters){
        keys(filters,"ingredient","diet","spicy","texture","max_price_lei","max_walk_min","open_now_only","gluten_free");
        for(var e:filters.entrySet()){
            if(e.getValue()==null)continue;
            switch(e.getKey()){
                case "ingredient"->text(e.getValue(),e.getKey(),120);
                case "diet"->choice(e.getValue(),e.getKey(),"vegetarian","vegan","pescatarian","no_red_meat");
                case "texture"->choice(e.getValue(),e.getKey(),"cremos","crocant","supa","usor");
                case "max_price_lei"->money(e.getValue(),e.getKey());
                case "max_walk_min"->integer(e.getValue(),e.getKey(),3,45);
                default->{if(!(e.getValue() instanceof Boolean))throw PersonalError.validation(e.getKey());}
            }
        }
        return filters;
    }
    public Map<String,Object> query(Map<String,Object> body,Preferences profile,boolean personalized,boolean recommendations,UUID owner){
        if(recommendations)keys(body,"context","exclude_offer_ids","allergen_policy","limit");
        else keys(body,"context","query","filters","allergen_policy","limit");
        Context context=context(object(body.get("context"),"context"));
        String text=null;
        if(body.get("query")!=null){if(!(body.get("query") instanceof String q)||q.length()>120)throw PersonalError.validation("query");text=(String)body.get("query");}
        String policy=choice(body.getOrDefault("allergen_policy","strict"),"allergen_policy","strict","show_unverified");
        int limit=integer(body.getOrDefault("limit",recommendations?recommendationLimit:20),"limit",1,recommendations?3:50);
        Map<String,Object> understood=understood(text);
        var effective=fields("max_price_lei",context.budget(),"max_walk_min",context.maxWalk());
        effective.putAll(understood);effective.putAll(filters(object(body.getOrDefault("filters",Map.of()),"filters")));
        filters(effective);
        Set<String> excluded=new HashSet<>(strings(body.getOrDefault("exclude_offer_ids",List.of()),"exclude_offer_ids",100,64));
        for(String key:excluded)offerId(key);
        var all=eligible(profile,effective,policy,context);
        if(recommendations && owner!=null){
            var dimensions=ranking.dimensions(owner);var scores=new HashMap<String,Integer>();
            for(var offer:all){
                String key=(String)offer.get("offer_id");int score=ranking.vote(owner,key,evidence.presentationFingerprint(offerId(key)))*3;
                Object spice=object(offer.get("recipe"),"recipe").get("spice_level");
                if(profile.spice_preference()==null && dimensions.containsKey("spice") && spice instanceof Number n)score-=Math.abs(n.intValue()-dimensions.get("spice"));
                if(dimensions.containsKey("richness") && offer.get("portion_g") instanceof Number n)score+=(dimensions.get("richness")-3)*(n.intValue()/100);
                if(dimensions.getOrDefault("exploration",3)>3 && ranking.vote(owner,key,evidence.presentationFingerprint(offerId(key)))==0)score++;
                scores.put(key,score);
            }
            all.sort(Comparator.<Map<String,Object>>comparingInt(o->scores.get((String)o.get("offer_id"))).reversed());
        }
        var available=all.stream().filter(o->!excluded.contains(o.get("offer_id"))).toList();
        List<Map<String,Object>> results=recommendations?diverse(available,limit):available.stream().limit(limit).toList();
        String state=results.isEmpty()?(recommendations&&!all.isEmpty()&&!excluded.isEmpty()?"exhausted":"empty"):(results.size()<limit?"partial":"ok");
        var response=fields("state",state,"total",recommendations?results.size():available.size(),"results",results,"actions",List.of(),"applied_profile_restrictions",personalized);
        if(!recommendations)response.putAll(fields("understood",understood,"effective_filters",effective,"active_restrictions",personalized?
            fields("diet",profile.diet(),"gluten_free",profile.gluten_free(),"avoided_ingredients",profile.avoided_ingredients(),"avoided_allergens",profile.avoided_allergens(),"allergen_policy",policy):null));
        return response;
    }
    public List<Map<String,Object>> eligible(Preferences profile,Map<String,Object> filters,String policy,Context context){
        var selected=fields("diet",filters.get("diet")==null?"none":filters.get("diet"),"gluten_free",Boolean.TRUE.equals(filters.get("gluten_free")));
        Preferences explicit=Preferences.parse(selected);
        List<Map<String,Object>> results=new ArrayList<>();
        for(var original:catalog.candidates()){
            if(!pocOfferIds.isEmpty()&&!pocOfferIds.contains(original.get("offer_id")))continue;
            var offer=new LinkedHashMap<>(original);
            if(!"available".equals(offer.get("availability")))continue;
            var proof=evidence.read(offerId((String)offer.get("offer_id")));
            var decision=strict.evaluate(proof,profile,explicit,policy);if(!decision.eligible())continue;
            String search=Preferences.normalize(offer.get("dish_name")+" "+Objects.toString(offer.get("description"),"")+" "+String.join(" ",proof.ingredients()));
            if(filters.get("ingredient") instanceof String needle && Arrays.stream(Preferences.normalize(needle).split(" ")).anyMatch(word->!search.contains(word)))continue;
            if(filters.get("max_price_lei")!=null && (!(offer.get("price_lei") instanceof String p)||new BigDecimal(p).compareTo(money(filters.get("max_price_lei"),"max_price_lei"))>0))continue;
            var recipe=object(offer.get("recipe"),"recipe");Object spice=recipe.get("spice_level");
            if(filters.get("spicy") instanceof Boolean spicy && (!(spice instanceof Number n)||(spicy?n.intValue()==0:n.intValue()>0)))continue;
            // No verified texture/opening metadata is present yet: never assert a match.
            if(filters.get("texture")!=null || Boolean.TRUE.equals(filters.get("open_now_only")))continue;
            Integer max=filters.get("max_walk_min")==null?null:(Integer)filters.get("max_walk_min");
            var walk=geography.walk(context.origin(),offer.get("lat"),offer.get("lng"),max);
            if(max!=null && (walk==null||!Boolean.TRUE.equals(walk.get("meets_max_walk"))))continue;
            offer.put("walk",walk);offer.put("unverified_allergens",decision.unverifiedAllergens());
            var reasons=new ArrayList<Object>();
            if(filters.get("max_price_lei")!=null)reasons.add(fields("code","within_budget","text","În bugetul ales"));
            if(max!=null)reasons.add(fields("code","walk_time","text","În limita de mers aleasă"));
            if(filters.get("ingredient")!=null)reasons.add(fields("code","matches_search","text","Se potrivește căutării"));
            offer.put("reasons",reasons);results.add(offer);
        }
        results.sort(Comparator.<Map<String,Object>>comparingInt(o->score(o,profile,context)).reversed().thenComparing(o->(String)o.get("offer_id")));
        return results;
    }
    private int score(Map<String,Object> offer,Preferences p,Context c){
        int score=0;Object spice=object(offer.get("recipe"),"recipe").get("spice_level");
        if(spice instanceof Number n){if(p.spice_preference()!=null)score-=Math.abs(n.intValue()-p.spice_preference());if(c.moods().contains("spicy"))score+=n.intValue();}
        if(offer.get("portion_g") instanceof Number n){if(c.moods().contains("hearty"))score+=n.intValue()/100;if(c.moods().contains("light"))score-=n.intValue()/100;}
        return score;
    }
    public static List<Map<String,Object>> diverse(List<Map<String,Object>> candidates,int limit){
        var remaining=new ArrayList<>(candidates);var results=new ArrayList<Map<String,Object>>();var locations=new HashSet<Object>();var dishes=new HashSet<Object>();
        while(!remaining.isEmpty()&&results.size()<limit){
            var best=remaining.stream().filter(o->!dishes.contains(o.get("dish_id"))).min(Comparator.comparing(o->locations.contains(o.get("location_id")))).orElse(null);
            if(best==null)break;results.add(best);remaining.remove(best);locations.add(best.get("location_id"));dishes.add(best.get("dish_id"));
        }
        return results;
    }
}
