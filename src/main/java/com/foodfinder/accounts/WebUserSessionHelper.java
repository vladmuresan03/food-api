package com.foodfinder.accounts;

import com.foodfinder.personal.PersonalSettings;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * First-party browser session helper for optional web accounts.
 * Uses the same opaque 256-bit token + SHA-256 DB lookup as mobile Bearer auth,
 * delivered exclusively via an HttpOnly, SameSite=Lax cookie (__Host- prefixed on HTTPS).
 */
@Component
public class WebUserSessionHelper {

    public static final String SECURE_COOKIE_NAME = "__Host-ff_user";
    public static final String PLAIN_COOKIE_NAME = "ff_user";

    private final UserAccountService accountService;
    private final PersonalSettings personalSettings;

    public WebUserSessionHelper(UserAccountService accountService, PersonalSettings personalSettings) {
        this.accountService = accountService;
        this.personalSettings = personalSettings;
    }

    public String cookieName() {
        return personalSettings.secureCookie() ? SECURE_COOKIE_NAME : PLAIN_COOKIE_NAME;
    }

    public Optional<AccountModels.AuthenticatedUser> currentUser(HttpServletRequest request) {
        String raw = extractCookie(request);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        return accountService.authenticate(raw);
    }

    public void setSessionCookie(HttpServletResponse response, String rawToken, Instant expiresAt) {
        long maxAgeSeconds = Math.max(60L, Duration.between(Instant.now(), expiresAt).getSeconds());
        ResponseCookie cookie = ResponseCookie.from(cookieName(), rawToken)
                .httpOnly(true)
                .secure(personalSettings.secureCookie())
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAgeSeconds)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clearSessionCookie(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(cookieName(), "")
                .httpOnly(true)
                .secure(personalSettings.secureCookie())
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public String clientIp(HttpServletRequest request) {
        String cfIp = request.getHeader("CF-Connecting-IP");
        if (cfIp != null && !cfIp.isBlank()) return cfIp.trim();
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        return request.getRemoteAddr();
    }

    public String webDeviceLabel(HttpServletRequest request) {
        String ua = request.getHeader("User-Agent");
        if (ua == null || ua.isBlank()) return "Browser Web";
        String low = ua.toLowerCase();
        String browser = low.contains("edg/") ? "Edge"
                : low.contains("firefox/") ? "Firefox"
                : (low.contains("chrome/") || low.contains("crios/")) ? "Chrome"
                : low.contains("safari/") ? "Safari"
                : "Browser";
        String os = low.contains("iphone") || low.contains("ipad") ? "iOS"
                : low.contains("android") ? "Android"
                : low.contains("mac os") || low.contains("macintosh") ? "macOS"
                : low.contains("windows") ? "Windows"
                : low.contains("linux") ? "Linux"
                : "Web";
        return "Web · " + browser + " (" + os + ")";
    }

    public String safeReturnPath(String rawNext, String fallback) {
        if (rawNext == null || rawNext.isBlank()) return fallback;
        String trimmed = rawNext.trim();
        if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.contains("\r") || trimmed.contains("\n")) {
            return fallback;
        }
        if (trimmed.equals("/cont") || trimmed.startsWith("/cont?")
                || trimmed.equals("/pranz") || trimmed.startsWith("/pranz?")
                || trimmed.startsWith("/grup/")
                || trimmed.equals("/r") || trimmed.startsWith("/r/")
                || trimmed.startsWith("/p/")) {
            return trimmed;
        }
        return fallback;
    }

    private String extractCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        String primary = cookieName();
        for (Cookie c : cookies) {
            if (primary.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }
}
