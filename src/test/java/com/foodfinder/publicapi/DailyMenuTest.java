package com.foodfinder.publicapi;

import com.foodfinder.IntegrationTest;
import com.foodfinder.admin.DailyMenuAdminService;
import com.foodfinder.csv.MenuCsv;
import com.foodfinder.csv.MenuItemCsv;
import com.foodfinder.csv.ProductCsv;
import com.foodfinder.csv.RestaurantCsv;
import com.foodfinder.group.LunchOptions;
import com.foodfinder.group.MealPollService;
import com.foodfinder.menu.MenuFreshness;
import com.foodfinder.menu.MenuType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.io.StringReader;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@IntegrationTest
@AutoConfigureMockMvc
@Transactional
class DailyMenuTest {

    @Autowired MockMvc mvc;
    @Autowired PublicApiService publicApiService;
    @Autowired DailyMenuAdminService dailyMenuAdminService;
    @Autowired RestaurantCsv restaurantCsv;
    @Autowired MenuCsv menuCsv;
    @Autowired ProductCsv productCsv;
    @Autowired MenuItemCsv menuItemCsv;
    @Autowired LunchOptions lunchOptions;
    @Autowired MealPollService mealPollService;

    @Test
    void adminDailyMenuEndpointRequiresAuth() throws Exception {
        mvc.perform(post("/admin/api/daily-menus")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/api/daily-menus/sync-status"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/api/daily-menus/sync-status")
                        .with(httpBasic("test-admin", "test-password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intervalMinutes").value(10))
                .andExpect(jsonPath("$.windowStart").value("08:30"));
    }

    @Test
    void idempotentUpsertAutoExpirationAndPublicRenderWorkEndToEnd() throws Exception {
        LocalDate today = PublicApiService.todayBucharest();
        LocalDate yesterday = today.minusDays(1);
        LocalDate tomorrow = today.plusDays(1);

        String todayPayload = """
                {
                  "restaurant": {
                    "restaurantKey": "test-perla",
                    "name": "Restaurant Perla Test",
                    "addressLine": "Str. Louis Pasteur 56",
                    "city": "Cluj-Napoca",
                    "latitude": 46.7573,
                    "longitude": 23.5887,
                    "websiteUrl": "https://www.perla-restaurant.ro/meniul-zilei"
                  },
                  "menuKey": "test-perla-meniul-zilei-%s",
                  "menuName": "Meniul zilei",
                  "menuType": "DAILY",
                  "freshness": "VERIFIED_TODAY",
                  "servingHours": "12:00–15:00",
                  "sourceUrl": "https://www.perla-restaurant.ro/data/meniul-zilei.json",
                  "validFrom": "%s",
                  "validTo": "%s",
                  "items": [
                    {
                      "name": "Ciorbă rădăuțeană",
                      "sectionName": "Meniu de bază",
                      "price": 16.00,
                      "weightText": "400 ml",
                      "ingredients": [
                        {"name": "piept de pui", "isAllergen": false},
                        {"name": "smântână", "isAllergen": true, "allergenCode": "milk"}
                      ]
                    },
                    {
                      "name": "Piept de pui la grătar cu orez",
                      "sectionName": "Meniu de bază",
                      "price": 26.00,
                      "weightText": "350 g"
                    },
                    {
                      "name": "Ciorbă de fasole boabe - POST",
                      "sectionName": "Meniu de post",
                      "price": 15.00,
                      "tags": "de-post,vegetarian,vegan",
                      "weightText": "400 ml"
                    }
                  ]
                }
                """.formatted(today, today, today);

        // First upsert
        mvc.perform(post("/admin/api/daily-menus")
                        .with(httpBasic("test-admin", "test-password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(todayPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restaurantKey").value("test-perla"))
                .andExpect(jsonPath("$.freshness").value("VERIFIED_TODAY"))
                .andExpect(jsonPath("$.itemCount").value(3));

        // Second identical upsert must stay idempotent with 3 items
        mvc.perform(post("/admin/api/daily-menus")
                        .with(httpBasic("test-admin", "test-password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(todayPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.itemCount").value(3));

        // Seed an expired daily menu (yesterday) — must NEVER leak into public endpoints!
        dailyMenuAdminService.upsert(new DailyMenuAdminService.DailyMenuUpsertRequest(
                new DailyMenuAdminService.RestaurantUpsert(
                        "test-expired-venue", "Local Expirat", "Str. Veche 1", "Cluj-Napoca", null, null, null),
                "test-expired-meniul-zilei-" + yesterday,
                "Meniul de ieri",
                MenuType.DAILY,
                MenuFreshness.VERIFIED_TODAY,
                "12:00–15:00",
                null,
                yesterday,
                yesterday,
                null,
                true,
                List.of(new DailyMenuAdminService.DailyItemUpsert(
                        null, "Supă expirată", "Supe", null, new BigDecimal("20.00"),
                        "RON", "350 ml", 350, "Supe", null, true, 0, List.of()))
        ), "test-admin");

        // GET /api/daily-menus returns today's Perla and excludes yesterday's expired menu
        mvc.perform(get("/api/daily-menus").param("date", today.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveDate").value(today.toString()))
                .andExpect(jsonPath("$.nextWeekdayFallback").value(false))
                .andExpect(jsonPath("$.menus.length()").value(1))
                .andExpect(jsonPath("$.menus[0].restaurant.key").value("test-perla"))
                .andExpect(jsonPath("$.menus[0].freshness").value("VERIFIED_TODAY"))
                .andExpect(jsonPath("$.menus[0].minPrice").value(15.0))
                .andExpect(jsonPath("$.menus[0].maxPrice").value(26.0))
                .andExpect(jsonPath("$.menus[0].sections[0].items[0].ingredients[1].allergenCode").value("milk"));

        // Expired menu is 404 on direct /api/menus/{key} and excluded from /api/restaurants/{key}/menus
        mvc.perform(get("/api/menus/test-expired-meniul-zilei-" + yesterday))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/restaurants/test-expired-venue/menus"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        // GET /pranz renders Open Graph + freshness + quick filter attributes and hides expired menu
        mvc.perform(get("/pranz").param("date", today.toString()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Restaurant Perla Test")))
                .andExpect(content().string(containsString("✓ Verificat azi la ")))
                .andExpect(content().string(containsString("15–26 lei")))
                .andExpect(content().string(containsString("data-filter=\"veg\"")))
                .andExpect(content().string(containsString("data-filter=\"under40\"")))
                .andExpect(content().string(containsString("data-filter=\"verified\"")))
                .andExpect(content().string(containsString("id=\"near-me-btn\"")))
                .andExpect(content().string(containsString("id=\"walk10-btn\"")))
                .andExpect(content().string(containsString("id=\"sort-price-btn\"")))
                .andExpect(content().string(containsString("id=\"pick-random-btn\"")))
                .andExpect(content().string(containsString("id=\"copy-summary-btn\"")))
                .andExpect(content().string(containsString("data-lat=\"46.7573\"")))
                .andExpect(content().string(containsString("data-min-price=\"15\"")))
                .andExpect(content().string(containsString("data-veg=\"true\"")))
                .andExpect(content().string(containsString("data-under40=\"true\"")))
                .andExpect(content().string(containsString("data-freshness=\"VERIFIED_TODAY\"")))
                .andExpect(content().string(containsString("Veg / Post")))
                .andExpect(content().string(containsString("foodfinder://pranz")))
                .andExpect(content().string(containsString("property=\"og:title\"")))
                .andExpect(content().string(not(containsString("Supă expirată"))));

        // Weekend / empty-day fallback test: seed a menu for today+3 and simulate today+2 (no menu on today+2).
        LocalDate emptyDay = today.plusDays(2);
        LocalDate nextWeekday = today.plusDays(3);
        dailyMenuAdminService.upsert(new DailyMenuAdminService.DailyMenuUpsertRequest(
                new DailyMenuAdminService.RestaurantUpsert(
                        "test-perla", "Restaurant Perla Test", null, "Cluj-Napoca", null, null, null),
                "test-perla-meniul-zilei-" + nextWeekday,
                "Meniul de luni",
                MenuType.DAILY,
                MenuFreshness.VERIFIED_TODAY,
                "12:00–15:00",
                null,
                nextWeekday,
                nextWeekday,
                null,
                true,
                List.of(new DailyMenuAdminService.DailyItemUpsert(
                        null, "Supă de pui cu găluște", "Supe", null, new BigDecimal("16.00"),
                        "RON", "400 ml", 400, "Supe", null, true, 0, List.of()))
        ), "test-admin");

        Dtos.DailyMenusResponse onToday = publicApiService.dailyMenus(null, today);
        assertThat(onToday.nextWeekdayFallback()).isFalse();
        assertThat(onToday.effectiveDate()).isEqualTo(today);

        Dtos.DailyMenusResponse onEmptyDay = publicApiService.dailyMenus(null, emptyDay);
        assertThat(onEmptyDay.nextWeekdayFallback()).isTrue();
        assertThat(onEmptyDay.effectiveDate()).isEqualTo(nextWeekday);
        assertThat(onEmptyDay.menus()).hasSize(1);
        assertThat(onEmptyDay.menus().get(0).menuKey()).isEqualTo("test-perla-meniul-zilei-" + nextWeekday);
    }

    @Test
    void adminQuickPublishHtmlFormCreatesPublishedDailyMenu() throws Exception {
        LocalDate today = PublicApiService.todayBucharest();
        mvc.perform(get("/admin/daily-menus")
                        .with(httpBasic("test-admin", "test-password")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Publicare rapidă")));

        mvc.perform(post("/admin/daily-menus")
                        .with(httpBasic("test-admin", "test-password"))
                        .with(csrf())
                        .param("newRestaurantKey", "test-tabla-cluj")
                        .param("newRestaurantName", "Bistro Tablă Test")
                        .param("validFrom", today.toString())
                        .param("validTo", today.toString())
                        .param("freshness", "VERIFIED_TODAY")
                        .param("servingHours", "12:00–15:00")
                        .param("lines", "## Supe\nCiorbă de fasole | 18 | 350ml | fasole, legume\n## Fel 2\nTocăniță cu mămăligă - 28 lei"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/daily-menus"));

        mvc.perform(get("/api/daily-menus").param("date", today.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.menus[0].restaurant.key").value("test-tabla-cluj"))
                .andExpect(jsonPath("$.menus[0].sections.length()").value(2))
                .andExpect(jsonPath("$.menus[0].sections[0].items[0].name").value("Ciorbă de fasole"))
                .andExpect(jsonPath("$.menus[0].sections[1].items[0].price").value(28.0));
    }

    @Test
    void permanentAlaCarteVenuesAppearOnPranzAndGroupPollExcludingDrinksAndSides() throws Exception {
        LocalDate tomorrow = PublicApiService.todayBucharest().plusDays(1);

        restaurantCsv.parse(new StringReader("""
                restaurant_key,name,address_line,city,latitude,longitude,status
                test-thai-cluj,My Thai Test,Str. Eroilor 12,Cluj-Napoca,46.7700,23.5900,ACTIVE
                """), false);
        menuCsv.parse(new StringReader("""
                menu_key,restaurant_key,name,menu_type,status
                test-thai-drinks,test-thai-cluj,Băuturi,PERMANENT,PUBLISHED
                test-thai-food,test-thai-cluj,Meniu mâncare,PERMANENT,PUBLISHED
                """), false);
        productCsv.parse(new StringReader("""
                product_key,restaurant_key,name,description,tags,status
                thai-cola,test-thai-cluj,Coca-Cola 330ml,Băutură răcoritoare,vegan,ACTIVE
                thai-mix,test-thai-cluj,Vodka & Red Bull,Cocktail energizant,,ACTIVE
                thai-palinca,test-thai-cluj,Palincă de pere,vol. alc. 50%,,ACTIVE
                thai-starter,test-thai-cluj,Creamy dip,Aperitiv ușor,vegetarian,ACTIVE
                thai-naan,test-thai-cluj,Garlic Naan,Pâine indiană,vegetarian,ACTIVE
                thai-kit,test-thai-cluj,Home Pasta Kit,Paste crude pentru acasă,vegetarian,ACTIVE
                thai-sos,test-thai-cluj,Sos dulce-acrișor,Sos extra,vegan,ACTIVE
                thai-supa,test-thai-cluj,Supă de legume,Supă ușoară,vegetarian,ACTIVE
                thai-pad-veg,test-thai-cluj,Pad Thai vegetarian,Tăiței de orez cu legume și tofu,vegetarian,ACTIVE
                thai-vodka-pasta,test-thai-cluj,Penne alla vodka,Sos cremos de roșii cu vodka,vegetarian,ACTIVE
                thai-curry-vegan,test-thai-cluj,Curry verde cu legume,Lapte de cocos și legume,vegan,ACTIVE
                thai-pad-pui,test-thai-cluj,Pad Thai cu pui,Tăiței de orez cu pui,,ACTIVE
                """), false);
        menuItemCsv.parse(new StringReader("""
                menu_key,product_key,section_name,price,currency,available,sort_order
                test-thai-drinks,thai-cola,Răcoritoare,10.00,RON,true,0
                test-thai-food,thai-mix,Mixes,35.00,RON,true,0
                test-thai-food,thai-palinca,Tradiționale,25.00,RON,true,0
                test-thai-food,thai-starter,Startere,26.00,RON,true,0
                test-thai-food,thai-naan,Pâine Naan,14.00,RON,true,0
                test-thai-food,thai-kit,Pasta Kit,23.00,RON,true,0
                test-thai-food,thai-sos,Sosuri,8.00,RON,true,0
                test-thai-food,thai-supa,Supe,16.00,RON,true,1
                test-thai-food,thai-pad-veg,Wok,39.00,RON,true,2
                test-thai-food,thai-vodka-pasta,Paste,41.00,RON,true,2
                test-thai-food,thai-curry-vegan,Thai Curries,42.00,RON,true,3
                test-thai-food,thai-pad-pui,Wok,44.00,RON,true,4
                """), false);

        var offers = publicApiService.permanentVenueOffers();
        var thai = offers.stream()
                .filter(o -> "test-thai-cluj".equals(o.restaurant().key()))
                .findFirst()
                .orElseThrow();

        // Drinks, mixes, spirits, starters, naan, pasta kits, sauces, and light soups must NOT lower minMainPrice below real mains (39 lei).
        assertThat(thai.minMainPrice()).isEqualByComparingTo("39.00");
        assertThat(thai.hasVegetarian()).isTrue();
        assertThat(thai.hasVegan()).isTrue();
        assertThat(thai.foodDishes()).extracting(Dtos.PermanentDish::name)
                .contains("Penne alla vodka")
                .doesNotContain("Coca-Cola 330ml", "Vodka & Red Bull", "Palincă de pere", "Garlic Naan", "Home Pasta Kit", "Sos dulce-acrișor");
        assertThat(thai.featuredDishes()).extracting(Dtos.PermanentDish::name)
                .doesNotContain("Coca-Cola 330ml", "Sos dulce-acrișor", "Palincă de pere", "Vodka & Red Bull");
        assertThat(thai.cuisineHighlights()).contains("Wok", "Thai Curries");

        // /pranz renders segmented tabs + à la carte section + JSON index without drinks/sauces
        mvc.perform(get("/pranz").param("date", tomorrow.toString()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-source-mode=\"all\"")))
                .andExpect(content().string(containsString("data-source-mode=\"daily\"")))
                .andExpect(content().string(containsString("data-source-mode=\"permanent\"")))
                .andExpect(content().string(containsString("id=\"alacarte-section\"")))
                .andExpect(content().string(containsString("My Thai Test")))
                .andExpect(content().string(containsString("Meniu permanent")))
                .andExpect(content().string(containsString("de la 39 lei")))
                .andExpect(content().string(containsString("Pad Thai vegetarian")))
                .andExpect(content().string(containsString("id=\"alacarte-index\"")))
                .andExpect(content().string(not(containsString("Coca-Cola 330ml"))))
                .andExpect(content().string(not(containsString("Sos dulce-acrișor"))));

        // GET /api/permanent-venues exposes the same server-computed à la carte projection for mobile
        mvc.perform(get("/api/permanent-venues"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.restaurant.key == 'test-thai-cluj')].minMainPrice").value(39.0))
                .andExpect(jsonPath("$[?(@.restaurant.key == 'test-thai-cluj')].hasVegetarian").value(true));

        // /grup/nou renders the à la carte venue with source switcher and allows creating an evening 19:30 poll
        mvc.perform(get("/grup/nou").param("date", tomorrow.toString()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-source-mode=\"permanent\"")))
                .andExpect(content().string(containsString("My Thai Test")))
                .andExpect(content().string(containsString("data-source=\"permanent\"")))
                .andExpect(content().string(containsString("de la 39 lei")));

        var thaiOpt = lunchOptions.on(tomorrow).stream()
                .filter(o -> "test-thai-cluj".equals(o.restaurantKey()) && o.isPermanent())
                .findFirst()
                .orElseThrow();
        var pollId = mealPollService.create(
                new MealPollService.NewPoll(tomorrow, LocalTime.of(19, 30), "Piața Unirii", 3, List.of(thaiOpt.id())),
                "host-token");
        var view = mealPollService.read(pollId, "host-token");
        assertThat(view.places()).hasSize(1);
        assertThat(view.places().getFirst().name()).isEqualTo("My Thai Test");
        assertThat(view.places().getFirst().priceLabel()).isEqualTo("de la 39 lei");
    }
}
