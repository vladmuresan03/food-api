package com.foodfinder.restrictions;

import com.foodfinder.personal.AnonymousSessions;
import com.foodfinder.personal.Preferences;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;

/** Internal ingestion boundary, not a public assertion endpoint. No inference or seed data.
 * Fingerprint excludes price/availability but binds declarations to current recipe-bearing data. */
@Service
public class OfferEvidenceStore {
    private final JdbcTemplate jdbc; private final ObjectMapper mapper; private final Clock clock;
    public OfferEvidenceStore(JdbcTemplate jdbc,ObjectMapper mapper,Clock clock) { this.jdbc=jdbc;this.mapper=mapper;this.clock=clock; }
    public String fingerprint(long offerId) {
        var product=jdbc.queryForList("""
            SELECT mi.menu_id,mi.product_id,mi.restaurant_id,mi.spice_level,p.name,p.description,
                   p.weight_text,p.weight_grams,p.category,p.tags
            FROM menu_item mi JOIN product p ON p.id=mi.product_id WHERE mi.id=?
            """,offerId);
        if(product.isEmpty()) throw new NoSuchElementException("Offer not found");
        var ingredients=jdbc.queryForList("""
            SELECT i.position,i.name,i.is_allergen,i.allergen_code,i.percentage,i.origin_country
            FROM product_ingredient i JOIN menu_item mi ON mi.product_id=i.product_id
            WHERE mi.id=? ORDER BY i.position
            """,offerId);
        return AnonymousSessions.hash(mapper.writeValueAsString(List.of(product,ingredients)));
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public OfferEvidence read(long offerId) {
        var rows=jdbc.queryForList("SELECT * FROM offer_recipe_evidence WHERE offer_id=?",offerId);
        if(rows.isEmpty()) return OfferEvidence.unknown();
        var row=rows.getFirst();
        if(!row.get("fingerprint").equals(fingerprint(offerId))) return OfferEvidence.unknown();
        List<String> ingredients=Arrays.asList(mapper.readValue(row.get("ingredients").toString(),String[].class));
        List<OfferEvidence.Claim> claims=jdbc.query("SELECT kind,code,status FROM offer_verified_claim WHERE offer_id=? ORDER BY kind,code",
            (rs,n)->new OfferEvidence.Claim(rs.getString(1),rs.getString(2),rs.getString(3)),offerId);
        return new OfferEvidence(ingredients,(String)row.get("completeness"),(String)row.get("source"),
            (String)row.get("source_reference"),((Timestamp)row.get("verified_at")).toInstant(),claims);
    }
    /** Historical answers/votes bind to both source recipe fields and the verified declarations shown. */
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public String presentationFingerprint(long offerId) {
        return AnonymousSessions.hash(fingerprint(offerId)+mapper.writeValueAsString(read(offerId)));
    }
    /** Caller must supply the fingerprint that was actually verified, not merely an offer id. */
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public void recordVerified(long offerId,String verifiedFingerprint,OfferEvidence evidence) {
        validate(evidence);
        if(!fingerprint(offerId).equals(verifiedFingerprint)) throw new IllegalArgumentException("Recipe changed; verify again");
        jdbc.update("""
            INSERT INTO offer_recipe_evidence(offer_id,fingerprint,ingredients,completeness,source,source_reference,verified_at)
            VALUES (?,?,?::jsonb,?,?,?,?) ON CONFLICT(offer_id) DO UPDATE SET
            fingerprint=EXCLUDED.fingerprint,ingredients=EXCLUDED.ingredients,completeness=EXCLUDED.completeness,
            source=EXCLUDED.source,source_reference=EXCLUDED.source_reference,verified_at=EXCLUDED.verified_at
            """,offerId,verifiedFingerprint,mapper.writeValueAsString(evidence.ingredients()),evidence.completeness(),
            evidence.source(),evidence.sourceReference(),Timestamp.from(evidence.verifiedAt()));
        jdbc.update("DELETE FROM offer_verified_claim WHERE offer_id=?",offerId);
        for(var claim:evidence.claims()) jdbc.update("INSERT INTO offer_verified_claim(offer_id,kind,code,status) VALUES (?,?,?,?)",
            offerId,claim.kind(),claim.code(),claim.status());
    }
    private void validate(OfferEvidence e) {
        if(e.source()==null || !Set.of("menu","restaurant","staff").contains(e.source())
            || e.sourceReference()==null || e.sourceReference().isBlank() || e.verifiedAt()==null
            || e.verifiedAt().isAfter(clock.instant()) || !Set.of("partial","complete").contains(e.completeness())
            || e.ingredients().size()>100 || e.ingredients().stream().anyMatch(i->i.isBlank() || i.length()>200))
            throw new IllegalArgumentException("Verified evidence requires source, reference, time and recipe completeness");
        Set<String> keys=new HashSet<>();
        for(var c:e.claims()) {
            boolean valid=switch(c.kind()) {
                case "allergen" -> Preferences.ALLERGENS.contains(c.code());
                case "diet" -> Preferences.DIETS.contains(c.code()) && !c.code().equals("none");
                case "ingredient" -> !c.code().isBlank() && c.code().length()<=40 && Preferences.normalize(c.code()).equals(c.code());
                default -> false;
            };
            if(!valid || !Set.of("present","absent").contains(c.status()) || !keys.add(c.kind()+":"+c.code()))
                throw new IllegalArgumentException("Invalid or duplicate verified claim");
        }
    }
}
