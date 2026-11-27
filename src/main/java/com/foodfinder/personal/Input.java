package com.foodfinder.personal;

import java.math.BigDecimal;
import java.util.*;

/** Strict shared input helpers: no coercion, explicit null stays distinct from absence. */
public final class Input {
    private Input() {}
    public static Map<String,Object> fields(Object... values) {
        var map=new LinkedHashMap<String,Object>();
        for(int i=0;i<values.length;i+=2) map.put((String)values[i],values[i+1]);
        return map;
    }
    public static Map<String,Object> object(Object value,String field) {
        if(!(value instanceof Map<?,?> map)) throw PersonalError.validation(field);
        var result=new LinkedHashMap<String,Object>();
        map.forEach((k,v)->{if(!(k instanceof String)) throw PersonalError.validation(field);result.put((String)k,v);});
        return result;
    }
    public static void keys(Map<String,Object> map,String... allowed) {
        Set<String> keys=Set.of(allowed);
        for(String key:map.keySet()) if(!keys.contains(key)) throw PersonalError.validation(key);
    }
    public static String text(Object value,String field,int max) {
        if(!(value instanceof String s) || s.isBlank() || s.length()>max) throw PersonalError.validation(field);
        return s;
    }
    public static int integer(Object value,String field,int min,int max) {
        if(!(value instanceof Integer n) || n<min || n>max) throw PersonalError.validation(field);
        return n;
    }
    public static BigDecimal money(Object value,String field) {
        String s=text(value,field,13);
        if(!s.matches("(0|[1-9][0-9]{0,9})\\.[0-9]{2}")) throw PersonalError.validation(field);
        return new BigDecimal(s);
    }
    public static String choice(Object value,String field,String... allowed) {
        String s=text(value,field,80);if(!Set.of(allowed).contains(s)) throw PersonalError.validation(field);return s;
    }
    public static List<String> strings(Object value,String field,int max,int length) {
        if(!(value instanceof List<?> list) || list.size()>max) throw PersonalError.validation(field);
        var result=new ArrayList<String>();for(Object entry:list) result.add(text(entry,field,length));
        if(new HashSet<>(result).size()!=result.size()) throw PersonalError.validation(field);return result;
    }
    public static long offerId(String key) {
        if(key==null || !key.matches("of_[1-9][0-9]*")) throw missing();
        try{return Long.parseLong(key.substring(3));}catch(NumberFormatException e){throw missing();}
    }
    public static UUID uuid(String key) {
        try{return UUID.fromString(key);}catch(IllegalArgumentException e){throw missing();}
    }
    public static PersonalError missing(){return new PersonalError(404,"not_found","Nu găsim ce ai cerut.",null);}
}
