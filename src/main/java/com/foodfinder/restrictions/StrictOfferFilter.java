package com.foodfinder.restrictions;

import com.foodfinder.personal.Preferences;
import org.springframework.stereotype.Service;
import java.util.*;

/** Shared by future discovery/calibration. Applies only selected restrictions.
 * Explicit restrictions are unioned with the saved profile; they cannot clear it. */
@Service
public class StrictOfferFilter {
    public record Restrictions(Set<String> diets,Set<String> ingredients,Set<String> allergens) {
        public Restrictions {
            diets=Set.copyOf(diets);ingredients=Set.copyOf(ingredients);allergens=Set.copyOf(allergens);
        }
        public static Restrictions from(Preferences p) {
            Set<String> allergens=new HashSet<>(p.avoided_allergens());
            if(p.gluten_free()) allergens.add("gluten");
            return new Restrictions(p.diet().equals("none")?Set.of():Set.of(p.diet()),Set.copyOf(p.avoided_ingredients()),allergens);
        }
        public Restrictions plus(Restrictions other) {
            return new Restrictions(union(diets,other.diets),union(ingredients,other.ingredients),union(allergens,other.allergens));
        }
        private static Set<String> union(Set<String> a,Set<String> b) { var result=new HashSet<>(a);result.addAll(b);return result; }
    }
    public record Decision(boolean eligible,List<String> excludedBy,List<String> unverifiedAllergens) {}
    public Decision evaluate(OfferEvidence evidence,Preferences profile,Preferences explicit,String requestPolicy) {
        if(requestPolicy!=null && !Set.of("strict","show_unverified").contains(requestPolicy))
            throw new IllegalArgumentException("Invalid per-request allergen policy");
        Restrictions restrictions=Restrictions.from(profile).plus(Restrictions.from(explicit));
        List<String> excluded=new ArrayList<>(),unverified=new ArrayList<>();
        restrictions.diets().stream().sorted().forEach(d->{
            if(!evidence.status("diet",d).equals("present")) excluded.add("diet:"+d);
        });
        restrictions.ingredients().stream().sorted().forEach(i->{
            if(!evidence.status("ingredient",i).equals("absent")) excluded.add("ingredient:"+i);
        });
        restrictions.allergens().stream().sorted().forEach(a->{
            String status=evidence.status("allergen",a);
            if(status.equals("present")) excluded.add("allergen:"+a);
            else if(status.equals("unknown")) {
                if("show_unverified".equals(requestPolicy)) unverified.add(a);
                else excluded.add("allergen:"+a);
            }
        });
        return new Decision(excluded.isEmpty(),List.copyOf(excluded),List.copyOf(unverified));
    }
}
