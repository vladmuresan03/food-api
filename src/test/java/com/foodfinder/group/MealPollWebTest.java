package com.foodfinder.group;

import com.foodfinder.accounts.AuthRateLimiter;
import com.foodfinder.personal.PersonalSettings;
import com.foodfinder.publicapi.Dtos;
import com.foodfinder.publicapi.PublicApiService;
import com.foodfinder.publicapi.PublicShareController;
import com.foodfinder.security.SecurityConfig;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static com.foodfinder.publicapi.PublicApiService.BUCHAREST_ZONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest({MealPollController.class, PublicShareController.class})
@Import({MealPollService.class, SecurityConfig.class, LunchOptions.class, AuthRateLimiter.class})
class MealPollWebTest {
    private static final LocalDate DATE = LocalDate.now(BUCHAREST_ZONE).plusDays(1);
    private static final String A = "a".repeat(43), B = "b".repeat(43), C = "c".repeat(43);
    @Autowired MockMvc mvc;
    @Autowired MealPollService polls;
    @Autowired LunchOptions options;
    @Autowired JdbcTemplate db;
    @Autowired AuthRateLimiter limits;
    private final ObjectMapper json = new ObjectMapper();

    @TestConfiguration
    @EnableWebSecurity
    @EnableTransactionManagement
    static class Config {
        @Bean Clock clock() { return Clock.fixed(DATE.minusDays(1).atStartOfDay(BUCHAREST_ZONE).toInstant(), BUCHAREST_ZONE); }
        @Bean DataSource dataSource() {
            var ds = new DriverManagerDataSource("jdbc:h2:mem:group;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
            new JdbcTemplate(ds).execute("CREATE TABLE IF NOT EXISTS app_user (id UUID PRIMARY KEY)");
            new ResourceDatabasePopulator(
                    new ClassPathResource("db/migration/V17__meal_polls.sql"),
                    new ClassPathResource("db/migration/V18__meal_poll_user_accounts.sql")).execute(ds);
            return ds;
        }
        @Bean JdbcTemplate db(DataSource ds) { return new JdbcTemplate(ds); }
        @Bean DataSourceTransactionManager tx(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean PersonalSettings settings() { return new PersonalSettings(Duration.ofDays(1), true, List.of()); }
        @Bean PublicApiService api() {
            return new PublicApiService(null,null,null,null,null,null,null) {
                @Override public Dtos.DailyMenusResponse dailyMenus(LocalDate day) {
                    return new Dtos.DailyMenusResponse(day,day,false,"Europe/Bucharest",List.of(day),List.of(
                        card("a", "unu", new Dtos.Section("Meniuri", List.of(
                            item("a-1","40.00","de-post,vegetarian",true), item("a-2","43",null,true)))),
                        card("a","doi",new Dtos.Section("Desert",List.of(item("desert","12",null,true)))),
                        card("b","trei",new Dtos.Section("La alegere", List.of(
                            item("b-1","40.90","vegetarian",true), item("b-2",null,null,true)))),
                        card("c","patru",new Dtos.Section("Meniu", List.of(
                            item("c-1",null,null,true),item("c-2","28",null,false))))));
                }
            };
        }
    }

    private static Dtos.DailyMenuCard card(String venue,String menu,Dtos.Section section) {
        return new Dtos.DailyMenuCard(menu,menu,"DAILY","VERIFIED_TODAY","12:00–15:00",
                DATE,DATE,Instant.EPOCH,null,new Dtos.DailyMenuRestaurant(venue,"Bistro " + venue,
                "Strada test","Cluj-Napoca",null,null,null),null,null,"RON",List.of(section));
    }
    private static Dtos.Item item(String name,String price,String tags, boolean available) {
        return new Dtos.Item(name,name,null,price == null ? null : new BigDecimal(price),"RON",
                null,null,null,tags,null,available,null,List.of(),null,List.of(),null);
    }

    @BeforeEach void clean() { limits.clear(); db.update("DELETE FROM meal_poll"); }

    private record Browser(Cookie cookie, MockHttpSession session, String csrf) {}
    private Browser visit(String path) throws Exception {
        var result = mvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Set-Cookie",containsString("HttpOnly")))
                .andExpect(header().string("Set-Cookie",containsString("SameSite=Lax")))
                .andReturn();
        var body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        var token = Pattern.compile("name=\"_csrf\" content=\"([^\"]+)\"").matcher(body);
        assertThat(token.find()).isTrue();
        String cookie = result.getResponse().getHeader("Set-Cookie").split(";")[0].split("=")[1];
        return new Browser(new Cookie("ff_group",cookie),(MockHttpSession)result.getRequest().getSession(false),token.group(1));
    }

    private ResultActions send(Browser b, String path, Object body) throws Exception {
        return mvc.perform(post(path).session(b.session()).cookie(b.cookie())
                .header("X-CSRF-TOKEN",b.csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }
    private List<String> ids() {
        var choices = options.on(DATE);
        return List.of(choices.get(0).id(),choices.get(2).id(),choices.get(3).id());
    }
    private Map<String,Object> plan() {
        return new HashMap<>(Map.of("date",DATE.toString(),"departure","12:15","meetingPoint","Sora","expected",3,"options",ids()));
    }
    private String create(Browser organizer) throws Exception {
        var body = send(organizer,"/grup",plan()).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return "/grup/" + json.readTree(body).get("id").asString();
    }
    private Map<String,Object> ballot(String name,String... keys) {
        return Map.of("nickname",name,"pass",keys.length==0,"choices",List.of(keys));
    }

    @Test void lunchRendersAndFiltersAreBoundToOneRealOffer() throws Exception {
        mvc.perform(get("/pranz").param("date",DATE.toString())).andExpect(status().isOk())
                .andExpect(content().string(containsString("/grup/nou?date=" + DATE)))
                .andExpect(content().string(containsString("local=a&amp;meniu=unu")))
                .andExpect(content().string(containsString("3 restaurante cu oferte")));
        mvc.perform(get("/grup/nou").param("date",DATE.toString())).andExpect(status().isOk())
                .andExpect(content().string(containsString(ids().getFirst())))
                .andExpect(content().string(containsString("data-menu=\"unu\"")))
                .andExpect(content().string(containsString("40,90 lei")))
                .andExpect(content().string(containsString("id=\"venue-search\"")))
                .andExpect(content().string(containsString("id=\"tray\"")))
                .andExpect(content().string(containsString("id=\"near-btn\"")));
        for (String file : List.of("common.js","compose.js","poll.js","group.css")) {
            mvc.perform(get("/grup/ui/" + file)).andExpect(status().isOk());
        }
        var entries = options.on(DATE);
        assertThat(entries).hasSize(4);
        assertThat(entries.stream().filter(LunchOptions.Option::budget).toList()).hasSize(1);
        assertThat(entries.getFirst().vegetarian()).isTrue();
        assertThat(entries.getFirst().fasting()).isTrue();
        assertThat(entries.get(2).details()).contains("b-1","b-2");
        assertThat(entries.get(2).vegetarian()).isFalse();
        assertThat(entries.get(3).priceLabel()).isNull();
    }

    @Test void separateBrowsersVoteEditAndObserveTheSameFinalChoice() throws Exception {
        Browser host = visit("/grup/nou");
        String path = create(host);
        Browser ana = visit(path), radu = visit(path);
        String vote = path + "/vot", decide = path + "/alegere";
        mvc.perform(post(vote).cookie(ana.cookie()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(ballot("Ana","a")))).andExpect(status().isForbidden());
        send(host,vote,ballot("Vlad","a","b")).andExpect(status().isOk()).andExpect(jsonPath("$.organizer").value(true));
        send(ana,vote,ballot("vlad","b")).andExpect(status().isConflict());
        send(ana,vote,ballot("Ana","a","b")).andExpect(status().isOk()).andExpect(jsonPath("$.organizer").value(false));
        // Non-leader ("c") still cannot be confirmed even with 2/3 votes
        send(host,decide,Map.of("revision",2,"choice","c")).andExpect(status().isConflict());
        send(radu,vote,ballot("Radu")).andExpect(status().isOk()).andExpect(jsonPath("$.leaders.length()").value(2));
        send(radu,vote,ballot("Radu","b","c")).andExpect(status().isOk())
                .andExpect(jsonPath("$.votes.length()").value(3)).andExpect(jsonPath("$.counts.b").value(3))
                .andExpect(jsonPath("$.counts.a").value(2)).andExpect(jsonPath("$.leaders[0]").value("b"));
        send(visit(path),vote,ballot("Alt nume","c")).andExpect(status().isConflict());
        send(ana,decide,Map.of("revision",4,"choice","b")).andExpect(status().isForbidden());
        send(host,decide,Map.of("revision",3,"choice","b")).andExpect(status().isConflict());
        send(host,decide,Map.of("revision",4,"choice","a")).andExpect(status().isConflict());
        send(host,decide,Map.of("revision",4,"choice","b")).andExpect(status().isOk());
        send(ana,vote,ballot("Ana","a")).andExpect(status().isConflict());
        for (Browser b : List.of(host,ana,radu)) {
            var body = mvc.perform(get(path+"/stare").cookie(b.cookie())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.winner").value("b")).andExpect(jsonPath("$.organizer").value(b==host))
                    .andExpect(jsonPath("$.votes[?(@.mine == true)]",org.hamcrest.Matchers.hasSize(1)))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain(host.cookie().getValue(),ana.cookie().getValue(),"hash","csrf");
        }
    }

    @Test void unknownStaleDuplicateAndExpiredChoicesCannotBeUsed() throws Exception {
        Browser b = visit("/grup/nou");
        var plan = plan();
        plan.put("options",List.of("0".repeat(64)));
        send(b,"/grup",plan).andExpect(status().isConflict());
        plan.put("options",List.of(ids().getFirst(),options.on(DATE).get(1).id()));
        send(b,"/grup",plan).andExpect(status().isBadRequest());
        plan.put("options",List.of());
        send(b,"/grup",plan).andExpect(status().isBadRequest());
        plan.put("options",ids());
        plan.put("departure","15:00");
        send(b,"/grup",plan).andExpect(status().isBadRequest());
        plan.put("departure","12:15");
        plan.put("date",DATE.minusDays(2).toString());
        send(b,"/grup",plan).andExpect(status().isBadRequest());
        String path = create(b);
        send(b,path+"/vot",ballot("Vlad","bad")).andExpect(status().isBadRequest());
        send(b,path+"/vot",ballot("Vlad","b","b")).andExpect(status().isBadRequest());
        send(b,path+"/vot",Map.of("nickname","Vlad","choices",List.of(),"pass",false)).andExpect(status().isBadRequest());
        send(b,path+"/vot",ballot("Vlad","a")).andExpect(status().isOk());
        db.update("UPDATE meal_poll SET expires_at=TIMESTAMP '2000-01-01 00:00:00'");
        mvc.perform(get(path+"/stare").cookie(b.cookie())).andExpect(status().isNotFound());
        polls.purgeExpired();
        for (String table : List.of("meal_poll","meal_poll_option","meal_poll_vote")) {
            assertThat(db.queryForObject("SELECT count(*) FROM "+table,Integer.class)).isZero();
        }
    }

    @Test void aTieCanBeResolvedOnlyWhileVotingIsOpen() throws Exception {
        Browser host = visit("/grup/nou");
        String path = create(host);
        send(host, path + "/vot", ballot("Ana", "a")).andExpect(status().isOk());
        send(visit(path), path + "/vot", ballot("Ion", "b")).andExpect(status().isOk());
        send(visit(path), path + "/vot", ballot("Mira")).andExpect(status().isOk())
                .andExpect(jsonPath("$.leaders.length()").value(2));
        db.update("UPDATE meal_poll SET meal_date=?,departure=?", DATE.minusDays(1), LocalTime.MIDNIGHT);
        mvc.perform(get(path + "/stare").cookie(host.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.departed").value(true));
        send(host, path + "/vot", ballot("Ana", "b")).andExpect(status().isConflict());
        send(host, path + "/alegere", Map.of("revision", 3, "choice", "b")).andExpect(status().isConflict());
    }

    @Test void onePlaceAllPassAndConcurrentLastSeat() throws Exception {
        var id = polls.create(new MealPollService.NewPoll(DATE,LocalTime.NOON,"",2,List.of(ids().getFirst())),A);
        polls.vote(id,A,new MealPollService.Ballot("A",true,List.of()));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = List.of(B,C).stream().map(token -> pool.submit(() -> {
                start.await();
                try {
                    polls.vote(id,token,new MealPollService.Ballot(token.substring(0,1),true,List.of()));
                    return 1;
                } catch (IllegalStateException full) {
                    assertThat(full).hasMessageContaining("toate răspunsurile");
                    return 0;
                }
            })).toList();
            start.countDown();
            assertThat(results.getFirst().get(10,TimeUnit.SECONDS)+results.getLast().get(10,TimeUnit.SECONDS)).isOne();
        }
        var view = polls.read(id,A);
        assertThat(view.votes()).hasSize(2);
        assertThat(view.leaders()).isEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                polls.decide(id,A,new MealPollService.Decision(view.revision(),"a")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void organizerCanConfirmEarlyAndCookieLessReadWorks() throws Exception {
        Browser host = visit("/grup/nou");
        String path = create(host);
        // Zero votes -> organizer still cannot confirm
        send(host, path + "/alegere", Map.of("revision", 0, "choice", "a")).andExpect(status().isConflict());
        // Cookie-less GET /stare still succeeds as read-only viewer (e.g. strict in-app webviews)
        mvc.perform(get(path + "/stare"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.organizer").value(false))
                .andExpect(jsonPath("$.votes.length()").value(0));
        // 1 of 3 voted -> organizer can confirm leading venue without waiting for absent colleague
        send(host, path + "/vot", ballot("Vlad", "a")).andExpect(status().isOk());
        send(host, path + "/alegere", Map.of("revision", 1, "choice", "a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.winner").value("a"));
    }

    @Test void cafeteriaSeparateCoursePricingComputesRealLunchTotal() {
        var cafeteria = new Dtos.DailyMenuCard(
                "stradale-today", "Meniul Zilei", "DAILY", "VERIFIED_TODAY", "11:30–15:30",
                DATE, DATE, Instant.now(), null,
                new Dtos.DailyMenuRestaurant("stradale", "Stradale", "Str. Emerson 4", "Cluj-Napoca", null, null, null),
                new BigDecimal("14"), new BigDecimal("30"), "RON",
                List.of(
                        new Dtos.Section("Supe & Ciorbe", List.of(
                                item("supa-legume", "14", "de-post,vegetarian", true))),
                        new Dtos.Section("Fel principal", List.of(
                                item("pui-gratar", "30", null, true),
                                item("tofu-legume", "28", "de-post,vegetarian", true))),
                        new Dtos.Section("Desert", List.of(
                                item("clatite", "10", null, true)))
                ));
        var est = LunchOptions.estimateRealLunchPrice(cafeteria);
        assertThat(est.combinedCourses()).isTrue();
        // Real lunch = min soup (14) + min main (28) = 42 RON (NOT 10 lei dessert or 14 lei soup alone!)
        assertThat(est.minLunchPrice()).isEqualByComparingTo("42");

        var opts = LunchOptions.options(new Dtos.DailyMenusResponse(
                DATE, DATE, false, "Europe/Bucharest", List.of(DATE), List.of(cafeteria)));
        assertThat(opts).hasSize(1);
        assertThat(opts.getFirst().budget()).isFalse();
        assertThat(opts.getFirst().priceLabel()).contains("42 lei");
        assertThat(opts.getFirst().fasting()).isTrue();
    }

    @Test void permanentAlaCarteOptionsBuildDeterministicEveningSafeOffers() {
        var venue = new Dtos.PermanentVenueOffer(
                new Dtos.DailyMenuRestaurant("my-thai", "My Thai", "Str. Piezișă 10", "Cluj-Napoca",
                        new BigDecimal("46.76"), new BigDecimal("23.58"), null),
                "alacarte-my-thai",
                12, 206,
                new BigDecimal("39.00"), "RON",
                true, true,
                List.of("Wok", "Thai Curries"),
                List.of(
                        new Dtos.PermanentDish("pad-thai", "Pad Thai cu pui", "Wok", null,
                                new BigDecimal("44.00"), "RON", null, false, false, true),
                        new Dtos.PermanentDish("curry-veg", "Curry verde cu legume", "Thai Curries", null,
                                new BigDecimal("39.00"), "RON", "vegan,de-post", true, true, true)),
                List.of(
                        new Dtos.PermanentDish("pad-thai", "Pad Thai cu pui", "Wok", null,
                                new BigDecimal("44.00"), "RON", null, false, false, true),
                        new Dtos.PermanentDish("curry-veg", "Curry verde cu legume", "Thai Curries", null,
                                new BigDecimal("39.00"), "RON", "vegan,de-post", true, true, true)));

        var first = LunchOptions.permanentOptions(List.of(venue));
        var second = LunchOptions.permanentOptions(List.of(venue));
        assertThat(first).hasSize(1);
        var opt = first.getFirst();
        assertThat(opt.id()).isEqualTo(second.getFirst().id());
        assertThat(opt.isPermanent()).isTrue();
        assertThat(opt.sourceType()).isEqualTo("permanent");
        assertThat(opt.priceLabel()).isEqualTo("de la 39 lei");
        assertThat(opt.budget()).isTrue();
        assertThat(opt.vegetarian()).isTrue();
        assertThat(opt.fasting()).isTrue();
        assertThat(opt.closesAt()).isNull();
        assertThat(opt.meal()).contains("Wok", "Thai Curries");
        assertThat(opt.details()).contains("Pad Thai cu pui (44 lei)", "Curry verde cu legume (39 lei)");
        assertThat(opt.searchKeywords()).contains("Pad Thai", "Curry verde");
    }
}
