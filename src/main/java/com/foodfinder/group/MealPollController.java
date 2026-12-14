package com.foodfinder.group;

import com.foodfinder.accounts.AuthRateLimiter;
import com.foodfinder.personal.PersonalSettings;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.*;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;

import static com.foodfinder.group.MealPollService.*;

@Controller
@RequestMapping("/grup")
public class MealPollController {
    private static final String COOKIE = "ff_group";
    private final SecureRandom random = new SecureRandom();
    private final MealPollService polls;
    private final LunchOptions menu;
    private final PersonalSettings settings;
    private final AuthRateLimiter limits;

    public MealPollController(MealPollService polls, LunchOptions menu, PersonalSettings settings, AuthRateLimiter limits) {
        this.polls = polls;
        this.menu = menu;
        this.settings = settings;
        this.limits = limits;
    }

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
                       HttpServletResponse response, Model model) {
        initialize(token, response);
        model.addAttribute("pollId", id);
        return "public/group-poll";
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<Map<String, UUID>> create(@Valid @RequestBody NewPoll plan, HttpServletRequest request,
                                                     @CookieValue(name = COOKIE, required = false) String token) {
        if (!limits.tryConsume("group:create:" + request.getRemoteAddr(), 30, Duration.ofMinutes(1))) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", polls.create(plan, browser(token))));
    }

    @GetMapping("/{id}/stare")
    @ResponseBody
    public View read(@PathVariable UUID id, @CookieValue(name = COOKIE, required = false) String token) {
        String safeToken = (token != null && token.matches("[A-Za-z0-9_-]{43}")) ? token : null;
        return polls.read(id, safeToken);
    }

    @PostMapping(value = "/{id}/vot", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<View> vote(@PathVariable UUID id, @Valid @RequestBody Ballot ballot,
                                      @CookieValue(name = COOKIE, required = false) String token) {
        if (!limits.tryConsume("group:vote:" + id, 120, Duration.ofMinutes(1))) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        return ResponseEntity.ok(polls.vote(id, browser(token), ballot));
    }

    @PostMapping(value = "/{id}/alegere", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public View decide(@PathVariable UUID id, @Valid @RequestBody Decision decision,
                       @CookieValue(name = COOKIE, required = false) String token) {
        return polls.decide(id, browser(token), decision);
    }

    @ExceptionHandler(NotOrganizer.class)
    public ResponseEntity<ProblemDetail> unauthorized() {
        return ResponseEntity.of(ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN,
                "Doar organizatorul poate confirma locul.")).build();
    }
}
