package com.foodfinder.personal;

import java.util.LinkedHashMap;
import java.util.Map;

public final class PersonalError extends RuntimeException {
    public final int status;
    public final String code;
    public final String field;
    public PersonalError(int status, String code, String message, String field) {
        super(message); this.status=status; this.code=code; this.field=field;
    }
    public Map<String,Object> body() {
        Map<String,Object> details=new LinkedHashMap<>();
        details.put("code",code); details.put("message_ro",getMessage()); details.put("field",field);
        return Map.of("error",details);
    }
    public static PersonalError noSession() { return new PersonalError(401,"no_session","Creează sau reînnoiește sesiunea.",null); }
    public static PersonalError validation(String field) { return new PersonalError(422,"validation_error","Preferință invalidă.",field); }
    public static PersonalError csrf() { return new PersonalError(403,"csrf_failed","Cererea nu a putut fi verificată.",null); }
}
