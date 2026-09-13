package com.foodfinder.personal;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

@Service
public class AnonymousSessions {
    public record Session(UUID id,String csrfToken,Instant createdAt,Instant expiresAt) {}
    public static final String ATTRIBUTE=AnonymousSessions.class.getName();
    private final JdbcTemplate jdbc;
    private final PersonalSettings settings;
    private final Clock clock;
    private final SecureRandom random=new SecureRandom();
    public AnonymousSessions(JdbcTemplate jdbc,PersonalSettings settings,Clock clock) {
        this.jdbc=jdbc;this.settings=settings;this.clock=clock;
    }
    public static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private String secret() { byte[] bytes=new byte[32];random.nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    public String cookie(HttpServletRequest request) {
        String value=null;
        if(request.getCookies()!=null) for(Cookie cookie:request.getCookies()) if("ff_session".equals(cookie.getName())) {
            if(value!=null) return null;
            value=cookie.getValue();
        }
        return value!=null && value.matches("[A-Za-z0-9_-]{43}") ? value:null;
    }
    public Optional<Session> find(String token) {
        if(token==null) return Optional.empty();
        return jdbc.query("SELECT * FROM anonymous_session WHERE token_hash=? AND expires_at>?",
            (rs,n)->new Session(rs.getObject("id",UUID.class),rs.getString("csrf_token"),rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("expires_at").toInstant()),
            hash(token),Timestamp.from(clock.instant())).stream().findFirst();
    }
    @Transactional
    public Session bootstrap(HttpServletRequest request,HttpServletResponse response) {
        String token=cookie(request);
        Optional<Session> current=find(token);
        if(current.isPresent()) return renew(current.get(),token,response);
        token=secret(); Instant now=clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Session session=new Session(UUID.randomUUID(),secret(),now,now.plus(settings.sessionTtl()));
        jdbc.update("INSERT INTO anonymous_session(id,token_hash,csrf_token,created_at,expires_at) VALUES (?,?,?,?,?)",
            session.id(),hash(token),session.csrfToken(),Timestamp.from(now),Timestamp.from(session.expiresAt()));
        setCookie(response,token); return session;
    }
    public Session renew(Session session,String token,HttpServletResponse response) {
        Instant now=clock.instant(),expires=now.plus(settings.sessionTtl());
        int count=jdbc.update("UPDATE anonymous_session SET expires_at=GREATEST(expires_at,?) WHERE id=? AND expires_at>?",
                Timestamp.from(expires),session.id(),Timestamp.from(now));
        if(count!=1) throw PersonalError.noSession();
        setCookie(response,token);
        return new Session(session.id(),session.csrfToken(),session.createdAt(),expires.isAfter(session.expiresAt())?expires:session.expiresAt());
    }
    private void setCookie(HttpServletResponse response,String token) {
        response.addHeader("Set-Cookie",ResponseCookie.from("ff_session",token).httpOnly(true)
            .secure(settings.secureCookie()).sameSite("Lax").path("/v1").maxAge(settings.sessionTtl()).build().toString());
    }
    public static Session require(HttpServletRequest request) {
        Object value=request.getAttribute(ATTRIBUTE);
        if(!(value instanceof Session session)) throw PersonalError.noSession();
        return session;
    }
    /** Shared ownership guard for subsequent private resources. Never disclose another owner's resource. */
    public static void requireOwner(Session session,UUID owner) {
        if(!session.id().equals(owner)) throw new PersonalError(404,"not_found","Nu găsim ce ai cerut.",null);
    }
}
