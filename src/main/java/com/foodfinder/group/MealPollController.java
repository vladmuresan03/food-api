package com.foodfinder.group;

import com.foodfinder.accounts.AccountModels;
import com.foodfinder.accounts.AuthRateLimiter;
import com.foodfinder.accounts.WebUserSessionHelper;
import com.foodfinder.personal.PersonalSettings;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.*;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static com.foodfinder.group.MealPollService.*;

@Controller
@RequestMapping("/grup")
public class MealPollController {
    private static final String COOKIE = "ff_group";
    private static final DateTimeFormatter SHORT_DAY =
            DateTimeFormatter.ofPattern("EEE, d MMM", Locale.forLanguageTag("ro"));
    private final SecureRandom random = new SecureRandom();
    private final MealPollService polls;
    private final LunchOptions menu;
    private final PersonalSettings settings;
    private final AuthRateLimiter limits;
    private final ObjectProvider<WebUserSessionHelper> webSessionsProvider;

    public MealPollController(MealPollService polls, LunchOptions menu, PersonalSettings settings,
                              AuthRateLimiter limits, ObjectProvider<WebUserSessionHelper> webSessionsProvider) {
        this.polls = polls;
        this.menu = menu;
        this.settings = settings;
        this.limits = limits;
        this.webSessionsProvider = webSessionsProvider;
    }

    private Optional<AccountModels.AuthenticatedUser> currentUser(HttpServletRequest request) {
        WebUserSessionHelper helper = webSessionsProvider.getIfAvailable();
        return helper == null ? Optional.empty() : helper.currentUser(request);
    }

    public record ActivePollChip(UUID id, String label, String meta, boolean organizer, String winnerName) {}

    @ModelAttribute
    void privateResponse(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
    }

    // The URL only invites. The separate browser secret never goes into a link, HTML or API response.
    private void initialize(String token, HttpServletResponse response) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            byte[] secret = new byte[32];
            random.nextBytes(secret);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, token)
                .httpOnly(true).secure(settings.secureCookie()).sameSite("Lax").path("/grup")
                .maxAge(Duration.ofDays(8)).build().toString());
    }

    private static String browser(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("Permite cookie-urile pentru acest site și reîncarcă pagina.");
        }
        return token;
    }

    @GetMapping("/nou")
    public String compose(@RequestParam(required = false) LocalDate date,
                          @CookieValue(name = COOKIE, required = false) String token,
                          HttpServletRequest request,
                          HttpServletResponse response, Model model) {
        initialize(token, response);
        LocalDate today = polls.today();
        LocalDate last = today.plusDays(6);
        var slot = polls.defaultSlot(date);
        LocalDate day = slot.date();
        var venues = new LinkedHashMap<String, List<LunchOptions.Option>>();
        for (var option : menu.on(day)) {
            venues.computeIfAbsent(option.restaurantKey(), ignored -> new ArrayList<>()).add(option);
        }
        long dailyVenueCount = venues.values().stream()
                .filter(opts -> opts.stream().anyMatch(o -> !o.isPermanent()))
                .count();
        long permanentVenueCount = venues.values().stream()
                .filter(opts -> opts.stream().anyMatch(LunchOptions.Option::isPermanent))
                .count();
        Optional<AccountModels.AuthenticatedUser> accountUser = currentUser(request);
        List<ActivePollChip> myActivePolls = accountUser
                .map(u -> polls.listUserPolls(u.userId()).stream()
                        .filter(p -> !p.departed())
                        .limit(5)
                        .map(p -> new ActivePollChip(
                                p.id(),
                                String.join(" · ", p.placeNames()),
                                p.date().format(SHORT_DAY) + " " + String.format("%02d:%02d", p.departure().getHour(), p.departure().getMinute())
                                        + " · " + p.voteCount() + "/" + p.expected() + " voturi",
                                p.organizer(),
                                p.winnerName()))
                        .toList())
                .orElse(List.of());
        model.addAttribute("accountUser", accountUser.orElse(null));
        model.addAttribute("myActivePolls", myActivePolls);
        model.addAttribute("today", today);
        model.addAttribute("last", last);
        model.addAttribute("day", day);
        model.addAttribute("defaultTime", String.format("%02d:%02d", slot.time().getHour(), slot.time().getMinute()));
        model.addAttribute("shiftedToNextWorkday", slot.shiftedToNextWorkday());
        model.addAttribute("venues", venues.values());
        model.addAttribute("totalVenueCount", venues.size());
        model.addAttribute("dailyVenueCount", dailyVenueCount);
        model.addAttribute("permanentVenueCount", permanentVenueCount);
        return "public/group-new";
    }

    @GetMapping("/{id}")
    public String open(@PathVariable UUID id, @CookieValue(name = COOKIE, required = false) String token,
                       HttpServletRequest request,
                       HttpServletResponse response, Model model) {
        initialize(token, response);
        model.addAttribute("pollId", id);
        model.addAttribute("accountUser", currentUser(request).orElse(null));
        return "public/group-poll";
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<Map<String, UUID>> create(@Valid @RequestBody NewPoll plan, HttpServletRequest request,
                                                     @CookieValue(name = COOKIE, required = false) String token) {
        if (!limits.tryConsume("group:create:" + request.getRemoteAddr(), 30, Duration.ofMinutes(1))) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        UUID userId = currentUser(request).map(AccountModels.AuthenticatedUser::userId).orElse(null);
        UUID createdId = userId == null
                ? polls.create(plan, browser(token))
                : polls.create(plan, browser(token), userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", createdId));
    }

    @GetMapping("/{id}/stare")
    @ResponseBody
    public View read(@PathVariable UUID id, @CookieValue(name = COOKIE, required = false) String token,
                     HttpServletRequest request) {
        String safeToken = (token != null && token.matches("[A-Za-z0-9_-]{43}")) ? token : null;
        UUID userId = currentUser(request).map(AccountModels.AuthenticatedUser::userId).orElse(null);
        return userId == null ? polls.read(id, safeToken) : polls.read(id, safeToken, userId);
    }

    @PostMapping(value = "/{id}/vot", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<View> vote(@PathVariable UUID id, @Valid @RequestBody Ballot ballot,
                                     @CookieValue(name = COOKIE, required = false) String token,
                                     HttpServletRequest request) {
        if (!limits.tryConsume("group:vote:" + id, 120, Duration.ofMinutes(1))) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        UUID userId = currentUser(request).map(AccountModels.AuthenticatedUser::userId).orElse(null);
        View view = userId == null
                ? polls.vote(id, browser(token), ballot)
                : polls.vote(id, browser(token), userId, ballot);
        return ResponseEntity.ok(view);
    }

    @PostMapping(value = "/{id}/alegere", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public View decide(@PathVariable UUID id, @Valid @RequestBody Decision decision,
                       @CookieValue(name = COOKIE, required = false) String token,
                       HttpServletRequest request) {
        UUID userId = currentUser(request).map(AccountModels.AuthenticatedUser::userId).orElse(null);
        return userId == null
                ? polls.decide(id, browser(token), decision)
                : polls.decide(id, browser(token), userId, decision);
    }

    @ExceptionHandler(NotOrganizer.class)
    public ResponseEntity<ProblemDetail> unauthorized() {
        return ResponseEntity.of(ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN,
                "Doar organizatorul poate confirma locul.")).build();
    }
}
