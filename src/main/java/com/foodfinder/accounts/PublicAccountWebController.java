package com.foodfinder.accounts;

import com.foodfinder.group.MealPollService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Public web account pages & first-party cookie auth:
 *  - /cont (optional sign-in, sign-up, synced TasteProfile, "Sondajele mele", active sessions)
 *  - /cont/login, /cont/register, /cont/logout, /cont/logout-others, /cont/sesiuni/{id}/revoca (CSRF-protected)
 *  - /cont/stare (JSON auth/profile state for /pranz and /grup)
 *  - /cont/stergere (Google Play self-service web account deletion)
 *  - /confidentialitate (transparent privacy policy)
 */
@Controller
public class PublicAccountWebController {

    private static final int MAX_WEB_LOGINS_PER_15M_PER_IP = 20;
    private static final int MAX_WEB_LOGINS_PER_15M_PER_EMAIL = 10;
    private static final int MAX_WEB_REGISTERS_PER_HOUR_PER_IP = 8;
    private static final ZoneId BUCHAREST_ZONE = ZoneId.of("Europe/Bucharest");
    private static final DateTimeFormatter RO_DATE_TIME =
            DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.forLanguageTag("ro"));
    private static final DateTimeFormatter RO_POLL_DATE =
            DateTimeFormatter.ofPattern("EEE, d MMM", Locale.forLanguageTag("ro"));

    private final UserAccountService accountService;
    private final AuthRateLimiter rateLimiter;
    private final WebUserSessionHelper webSessions;
    private final ObjectProvider<MealPollService> mealPollsProvider;

    public PublicAccountWebController(
            UserAccountService accountService,
            AuthRateLimiter rateLimiter,
            WebUserSessionHelper webSessions,
            ObjectProvider<MealPollService> mealPollsProvider) {
        this.accountService = accountService;
        this.rateLimiter = rateLimiter;
        this.webSessions = webSessions;
        this.mealPollsProvider = mealPollsProvider;
    }

    private void applyPrivateHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
    }

    private static boolean wantsJson(HttpServletRequest request) {
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        return accept != null && accept.toLowerCase(Locale.ROOT).contains(MediaType.APPLICATION_JSON_VALUE);
    }

    public record SessionView(UUID id, String deviceLabel, String lastUsedLabel, String createdLabel, boolean current) {}

    public record PollRowView(
            UUID id, String dateLabel, String timeLabel, String meetingPoint,
            int voteCount, int expected, boolean organizer, boolean departed,
            String winnerName, String placesSummary) {}

    @GetMapping("/cont")
    public String accountPage(
            @RequestParam(required = false, defaultValue = "login") String tab,
            @RequestParam(required = false) String next,
            @RequestParam(required = false) String loggedOut,
            CsrfToken csrfToken,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        // Materialize deferred CSRF token + session BEFORE Thymeleaf flushes headers/buffer.
        if (csrfToken != null) csrfToken.getToken();
        applyPrivateHeaders(response);
        String safeNext = webSessions.safeReturnPath(next, "/cont");
        model.addAttribute("nextPath", safeNext);
        model.addAttribute("activeTab", "register".equalsIgnoreCase(tab) ? "register" : "login");
        if ("1".equals(loggedOut) && !model.containsAttribute("flashMessage")) {
            model.addAttribute("flashMessage", "Te-ai deconectat din acest browser.");
        }

        Optional<AccountModels.AuthenticatedUser> authOpt = webSessions.currentUser(request);
        if (authOpt.isEmpty()) {
            model.addAttribute("signedIn", false);
            return "public/account";
        }

        AccountModels.AuthenticatedUser auth = authOpt.get();
        AccountModels.UserProfileDto profile = accountService.loadProfile(auth.userId());
        AccountModels.TasteHintsDto taste = accountService.loadTasteHints(auth.userId());
        List<SessionView> sessions = accountService.listActiveSessions(auth.userId(), auth.sessionId())
                .stream()
                .map(s -> new SessionView(
                        s.id(),
                        s.deviceLabel(),
                        formatInstant(s.lastUsedAt()),
                        formatInstant(s.createdAt()),
                        s.current()))
                .toList();

        MealPollService pollsService = mealPollsProvider.getIfAvailable();
        List<PollRowView> polls = pollsService == null ? List.of()
                : pollsService.listUserPolls(auth.userId()).stream()
                .map(p -> new PollRowView(
                        p.id(),
                        p.date().format(RO_POLL_DATE),
                        String.format("%02d:%02d", p.departure().getHour(), p.departure().getMinute()),
                        p.meetingPoint(),
                        p.voteCount(),
                        p.expected(),
                        p.organizer(),
                        p.departed(),
                        p.winnerName(),
                        String.join(" · ", p.placeNames())))
                .toList();

        String initials = buildInitials(profile.displayName());
        model.addAttribute("signedIn", true);
        model.addAttribute("profile", profile);
        model.addAttribute("initials", initials);
        model.addAttribute("taste", taste);
        model.addAttribute("polls", polls);
        model.addAttribute("sessions", sessions);
        model.addAttribute("otherSessionsCount", Math.max(0, sessions.size() - 1));
        return "public/account";
    }

    @GetMapping(value = "/cont/stare", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> accountState(
            HttpServletRequest request,
            HttpServletResponse response) {
        applyPrivateHeaders(response);
        Optional<AccountModels.AuthenticatedUser> authOpt = webSessions.currentUser(request);
        if (authOpt.isEmpty()) {
            return ResponseEntity.ok(Map.of("authenticated", false));
        }
        AccountModels.AuthenticatedUser auth = authOpt.get();
        AccountModels.UserProfileDto profile = accountService.loadProfile(auth.userId());
        AccountModels.TasteHintsDto taste = accountService.loadTasteHints(auth.userId());
        MealPollService pollsService = mealPollsProvider.getIfAvailable();
        List<MealPollService.UserPollSummary> polls = pollsService == null
                ? List.of()
                : pollsService.listUserPolls(auth.userId());
        long activePolls = polls.stream().filter(p -> !p.departed() && p.winnerKey() == null).count();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authenticated", true);
        body.put("user", Map.of(
                "displayName", profile.displayName(),
                "email", profile.email(),
                "initials", buildInitials(profile.displayName())));
        body.put("taste", taste);
        body.put("activePollCount", activePolls);
        body.put("polls", polls);
        return ResponseEntity.ok(body);
    }

    @PostMapping("/cont/login")
    public Object webLogin(
            @RequestParam(defaultValue = "") String email,
            @RequestParam(defaultValue = "") String password,
            @RequestParam(required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applyPrivateHeaders(response);
        String ip = webSessions.clientIp(request);
        String emailKey = email.trim().toLowerCase(Locale.ROOT);
        if (!rateLimiter.tryConsume("login:ip:" + ip, MAX_WEB_LOGINS_PER_15M_PER_IP, Duration.ofMinutes(15))
                || (!emailKey.isEmpty() && !rateLimiter.tryConsume(
                "login:email:" + emailKey, MAX_WEB_LOGINS_PER_15M_PER_EMAIL, Duration.ofMinutes(15)))) {
            return authErrorResponse(request, HttpStatus.TOO_MANY_REQUESTS,
                    "Prea multe încercări de autentificare. Așteaptă câteva minute și încearcă din nou.",
                    "login", email, next, redirect);
        }
        try {
            AccountModels.AuthResponse auth = accountService.login(
                    new AccountModels.LoginRequest(email, password, webSessions.webDeviceLabel(request)));
            webSessions.setSessionCookie(response, auth.token(), auth.expiresAt());
            if (wantsJson(request)) {
                return ResponseEntity.ok(buildAuthJson(auth.user()));
            }
            return "redirect:" + webSessions.safeReturnPath(next, "/cont");
        } catch (UserAccountService.AccountException ex) {
            return authErrorResponse(request, ex.status(), ex.getMessage(), "login", email, next, redirect);
        }
    }

    @PostMapping("/cont/register")
    public Object webRegister(
            @RequestParam(defaultValue = "") String displayName,
            @RequestParam(defaultValue = "") String email,
            @RequestParam(defaultValue = "") String password,
            @RequestParam(required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applyPrivateHeaders(response);
        String ip = webSessions.clientIp(request);
        if (!rateLimiter.tryConsume("reg:ip:" + ip, MAX_WEB_REGISTERS_PER_HOUR_PER_IP, Duration.ofHours(1))) {
            return authErrorResponse(request, HttpStatus.TOO_MANY_REQUESTS,
                    "Prea multe încercări de creare cont. Încearcă din nou mai târziu.",
                    "register", email, next, redirect);
        }
        try {
            AccountModels.AuthResponse auth = accountService.register(
                    new AccountModels.RegisterRequest(email, password, displayName, webSessions.webDeviceLabel(request)));
            webSessions.setSessionCookie(response, auth.token(), auth.expiresAt());
            if (wantsJson(request)) {
                return ResponseEntity.status(HttpStatus.CREATED).body(buildAuthJson(auth.user()));
            }
            return "redirect:" + webSessions.safeReturnPath(next, "/cont");
        } catch (UserAccountService.AccountException ex) {
            redirect.addFlashAttribute("formDisplayName", displayName);
            return authErrorResponse(request, ex.status(), ex.getMessage(), "register", email, next, redirect);
        }
    }

    @PostMapping("/cont/logout")
    public Object webLogout(
            @RequestParam(required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyPrivateHeaders(response);
        webSessions.currentUser(request).ifPresent(user -> accountService.logout(user.sessionId()));
        webSessions.clearSessionCookie(response);
        if (wantsJson(request)) {
            return ResponseEntity.ok(Map.of("ok", true));
        }
        String target = webSessions.safeReturnPath(next, "/cont?loggedOut=1");
        return "redirect:" + target;
    }

    @PostMapping("/cont/logout-others")
    public String webLogoutOthers(
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applyPrivateHeaders(response);
        Optional<AccountModels.AuthenticatedUser> auth = webSessions.currentUser(request);
        if (auth.isEmpty()) {
            return "redirect:/cont";
        }
        accountService.logoutAll(auth.get().userId(), auth.get().sessionId());
        redirect.addFlashAttribute("flashMessage", "Toate celelalte dispozitive au fost deconectate.");
        return "redirect:/cont";
    }

    @PostMapping("/cont/sesiuni/{sessionId}/revoca")
    public String webRevokeSession(
            @PathVariable UUID sessionId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applyPrivateHeaders(response);
        Optional<AccountModels.AuthenticatedUser> authOpt = webSessions.currentUser(request);
        if (authOpt.isEmpty()) {
            return "redirect:/cont";
        }
        AccountModels.AuthenticatedUser auth = authOpt.get();
        try {
            accountService.revokeSession(auth.userId(), sessionId);
            if (sessionId.equals(auth.sessionId())) {
                webSessions.clearSessionCookie(response);
                return "redirect:/cont?loggedOut=1";
            }
            redirect.addFlashAttribute("flashMessage", "Sesiunea selectată a fost deconectată.");
        } catch (UserAccountService.AccountException ex) {
            redirect.addFlashAttribute("errorMessage", ex.getMessage());
        }
        return "redirect:/cont";
    }

    private Object authErrorResponse(
            HttpServletRequest request,
            HttpStatus status,
            String message,
            String tab,
            String email,
            String next,
            RedirectAttributes redirect) {
        if (wantsJson(request)) {
            return ResponseEntity.status(status).body(Map.of("ok", false, "error", message));
        }
        redirect.addFlashAttribute("errorMessage", message);
        redirect.addFlashAttribute("formEmail", email);
        String safeNext = webSessions.safeReturnPath(next, "");
        String suffix = safeNext.isEmpty() ? "" : "&next=" + java.net.URLEncoder.encode(safeNext, java.nio.charset.StandardCharsets.UTF_8);
        return "redirect:/cont?tab=" + tab + suffix;
    }

    private Map<String, Object> buildAuthJson(AccountModels.UserProfileDto user) {
        AccountModels.TasteHintsDto taste = accountService.loadTasteHints(user.id());
        MealPollService pollsService = mealPollsProvider.getIfAvailable();
        List<MealPollService.UserPollSummary> polls = pollsService == null
                ? List.of()
                : pollsService.listUserPolls(user.id());
        long activePolls = polls.stream().filter(p -> !p.departed() && p.winnerKey() == null).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("user", Map.of(
                "displayName", user.displayName(),
                "email", user.email(),
                "initials", buildInitials(user.displayName())));
        out.put("taste", taste);
        out.put("activePollCount", activePolls);
        out.put("polls", polls);
        return out;
    }

    private static String formatInstant(Instant instant) {
        if (instant == null) return "—";
        return instant.atZone(BUCHAREST_ZONE).format(RO_DATE_TIME);
    }

    private static String buildInitials(String displayName) {
        if (displayName == null || displayName.isBlank()) return "U";
        String[] parts = displayName.trim().split("\\s+");
        if (parts.length == 1) {
            return parts[0].substring(0, Math.min(2, parts[0].length())).toUpperCase(Locale.ROOT);
        }
        return (parts[0].substring(0, 1) + parts[parts.length - 1].substring(0, 1)).toUpperCase(Locale.ROOT);
    }

    @GetMapping("/cont/stergere")
    public String deleteAccountPage(CsrfToken csrfToken, Model model) {
        if (csrfToken != null) csrfToken.getToken();
        model.addAttribute("deleted", false);
        model.addAttribute("errorMessage", null);
        return "public/account-delete";
    }

    @PostMapping("/cont/stergere")
    public String deleteAccountSubmit(
            @RequestParam(defaultValue = "") String email,
            @RequestParam(defaultValue = "") String password,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        applyPrivateHeaders(response);
        String ip = webSessions.clientIp(request);
        if (!rateLimiter.tryConsume("webdel:ip:" + ip, 10, Duration.ofMinutes(15))) {
            model.addAttribute("deleted", false);
            model.addAttribute("errorMessage", "Prea multe încercări. Așteaptă câteva minute și încearcă din nou.");
            model.addAttribute("email", email);
            return "public/account-delete";
        }
        try {
            accountService.deleteAccountByCredentials(email, password);
            webSessions.clearSessionCookie(response);
            model.addAttribute("deleted", true);
            model.addAttribute("errorMessage", null);
        } catch (UserAccountService.AccountException ex) {
            model.addAttribute("deleted", false);
            model.addAttribute("errorMessage", ex.getMessage());
            model.addAttribute("email", email);
        }
        return "public/account-delete";
    }

    @GetMapping("/confidentialitate")
    public String privacyPolicyPage() {
        return "public/privacy";
    }
}
