package com.foodfinder.personal;

import java.text.Normalizer;
import java.util.*;

/** PUT is full replacement. Missing fields get explicit defaults, never inferred taste. */
public record Preferences(String diet, boolean gluten_free, List<String> avoided_ingredients,
                          List<String> avoided_allergens, String allergen_policy,
                          String usual_budget_lei, Integer spice_preference) {
    public static final Set<String> DIETS=Set.of("none","vegan","vegetarian","pescatarian","no_red_meat");
    public static final List<String> ALLERGENS=List.of("gluten","lactate","oua","peste","crustacee","fructe_cu_coaja","arahide","soia","susan","mustar","telina","lupin","moluste","sulfiti");
    public static final Set<String> FIELDS=Set.of("diet","gluten_free","avoided_ingredients","avoided_allergens","allergen_policy","usual_budget_lei","spice_preference");
    public Preferences { avoided_ingredients=List.copyOf(avoided_ingredients); avoided_allergens=List.copyOf(avoided_allergens); }
    public static Preferences defaults() { return parse(Map.of()); }
    public static String normalize(String value) {
        return Normalizer.normalize(value,Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT).replaceAll("\\s+"," ");
    }
    public static Preferences parse(Map<String,Object> input) {
        if(input==null) throw PersonalError.validation("body");
        for(String key:input.keySet()) if(!FIELDS.contains(key)) throw PersonalError.validation(key);
        String diet=choice(input,"diet","none",DIETS);
        String policy=choice(input,"allergen_policy","strict",Set.of("strict","show_unverified"));
        Object gluten=input.getOrDefault("gluten_free",false);
        if(!(gluten instanceof Boolean)) throw PersonalError.validation("gluten_free");
        List<String> ingredients=list(input,"avoided_ingredients",20,null);
        List<String> allergens=list(input,"avoided_allergens",14,Set.copyOf(ALLERGENS));
        Object budget=input.get("usual_budget_lei");
        if(budget!=null && (!(budget instanceof String s) || !s.matches("^(0|[1-9][0-9]{0,9})\\.[0-9]{2}$")))
            throw PersonalError.validation("usual_budget_lei");
        Object spice=input.get("spice_preference");
        if(spice!=null && (!(spice instanceof Integer n) || n<1 || n>5)) throw PersonalError.validation("spice_preference");
        return new Preferences(diet,(boolean)gluten,ingredients,allergens,policy,(String)budget,(Integer)spice);
    }
    private static String choice(Map<String,Object> input,String field,String fallback,Set<String> choices) {
        Object value=input.getOrDefault(field,fallback);
        if(!(value instanceof String s) || !choices.contains(s)) throw PersonalError.validation(field);
        return (String)value;
    }
    private static List<String> list(Map<String,Object> input,String field,int max,Set<String> allowed) {
        Object value=input.getOrDefault(field,List.of());
        if(!(value instanceof List<?> list) || list.size()>max) throw PersonalError.validation(field);
        Set<String> normalized=new TreeSet<>();
        for(Object entry:list) {
            if(!(entry instanceof String s) || s.length()>40 || normalize(s).isEmpty()) throw PersonalError.validation(field);
            String key=normalize((String)entry);
            if((allowed!=null && !allowed.contains(key)) || !normalized.add(key)) throw PersonalError.validation(field);
        }
        return List.copyOf(normalized);
    }
}
