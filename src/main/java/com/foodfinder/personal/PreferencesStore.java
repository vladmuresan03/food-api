package com.foodfinder.personal;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
public class PreferencesStore {
    public record Stored(Preferences preferences,Instant updatedAt) {}
    private final JdbcTemplate jdbc; private final ObjectMapper mapper; private final Clock clock;
    public PreferencesStore(JdbcTemplate jdbc,ObjectMapper mapper,Clock clock) { this.jdbc=jdbc;this.mapper=mapper;this.clock=clock; }
    public Stored read(AnonymousSessions.Session session) {
        return jdbc.query("SELECT owner_session_id,preferences::text,updated_at FROM explicit_preferences WHERE owner_session_id=?",
            (rs,n)-> {
                AnonymousSessions.requireOwner(session,rs.getObject(1,UUID.class));
                return new Stored(mapper.readValue(rs.getString(2),Preferences.class),rs.getTimestamp(3).toInstant());
            },session.id()).stream().findFirst().orElse(new Stored(Preferences.defaults(),null));
    }
    @Transactional
    public Stored replace(AnonymousSessions.Session session,Preferences preferences) {
        // The lock serializes identical PUTs; no-op replacement retains updated_at.
        List<UUID> owners=jdbc.query("SELECT id FROM anonymous_session WHERE id=? AND expires_at>? FOR UPDATE",
            (rs,n)->rs.getObject(1,UUID.class),session.id(),Timestamp.from(clock.instant()));
        if(owners.isEmpty()) throw PersonalError.noSession();
        AnonymousSessions.requireOwner(session,owners.getFirst());
        jdbc.update("""
            INSERT INTO explicit_preferences(owner_session_id,preferences,updated_at) VALUES (?,?::jsonb,?)
            ON CONFLICT(owner_session_id) DO UPDATE SET preferences=EXCLUDED.preferences,updated_at=EXCLUDED.updated_at
            WHERE explicit_preferences.preferences IS DISTINCT FROM EXCLUDED.preferences
            """,session.id(),mapper.writeValueAsString(preferences),Timestamp.from(clock.instant()));
        return read(session);
    }
    public boolean hasCompletedCalibration(AnonymousSessions.Session session) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM calibration_session WHERE owner_session_id=? AND state='completed')",Boolean.class,session.id()));
    }
    public Map<String,Object> response(Stored stored) {
        Map<String,Object> result=new LinkedHashMap<>(); Preferences p=stored.preferences();
        result.put("diet",p.diet());result.put("gluten_free",p.gluten_free());result.put("avoided_ingredients",p.avoided_ingredients());
        result.put("avoided_allergens",p.avoided_allergens());result.put("allergen_policy",p.allergen_policy());
        result.put("usual_budget_lei",p.usual_budget_lei());result.put("spice_preference",p.spice_preference());
        result.put("spice_set",p.spice_preference()!=null);result.put("updated_at",stored.updatedAt());return result;
    }
}
