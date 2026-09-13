package com.foodfinder.restrictions;

import java.time.Instant;
import java.util.*;

public record OfferEvidence(List<String> ingredients,String completeness,String source,
                            String sourceReference,Instant verifiedAt,List<Claim> claims) {
    public record Claim(String kind,String code,String status) {}
    public OfferEvidence { ingredients=List.copyOf(ingredients);claims=List.copyOf(claims); }
    public static OfferEvidence unknown() { return new OfferEvidence(List.of(),"unknown",null,null,null,List.of()); }
    public String status(String kind,String code) {
        return claims.stream().filter(c->c.kind().equals(kind)&&c.code().equals(code)).map(Claim::status).findFirst().orElse("unknown");
    }
}
