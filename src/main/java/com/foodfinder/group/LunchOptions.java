package com.foodfinder.group;

import com.foodfinder.personal.AnonymousSessions;
import com.foodfinder.publicapi.Dtos;
import com.foodfinder.publicapi.PublicApiService;
import com.foodfinder.publicapi.PublicShareController;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Translate the published lunch catalogue to choices. Prices always come from the server. */
@Component
public class LunchOptions {
    private static final Pattern SIDE = Pattern.compile(
            "\\b(desert\\w*|garnitur\\w*|bautur\\w*|racoritoare|sosuri|extra|paine|salate de insotire)\\b");
    private static final Pattern SOUP_SECTION = Pattern.compile(
            "\\b(supe?|ciorb\\w*|felul\\s*1|fel\\s*1)\\b");
    private static final Pattern MAIN_SECTION = Pattern.compile(
            "\\b(fel\\w*\\s*principal\\w*|felul\\s*2|fel\\s*2|preparate|mancar\\w*|gratar|grill|paste|pizza|burger)\\b");
    private static final Pattern COMBO_NAME = Pattern.compile(
            "\\b(meniu\\w*|combo|pachet|bento)\\b");
    private static final Pattern POST = Pattern.compile("\\b(vegan\\w*|post)\\b");
    private static final Pattern VEG = Pattern.compile("\\b(vegetarian\\w*|fara carne)\\b");
    private static final Pattern WEEKDAYS = Pattern.compile("\\b(l|luni)\\s*[-–—]\\s*(v|vineri)\\b");
    private static final Pattern INTERVAL = Pattern.compile(
            "\\b([01]?\\d|2[0-3]):([0-5]\\d)\\s*[-–—]\\s*([01]?\\d|2[0-3]):([0-5]\\d)\\b");
    private final PublicApiService api;

    public LunchOptions(PublicApiService api) { this.api = api; }

    public record Option(String id, String menuKey, String restaurantKey, String venue, String address, String hours,
                         String meal, String details, String priceLabel, boolean budget,
                         boolean vegetarian, boolean fasting,
                         String photoUrl, java.math.BigDecimal latitude, java.math.BigDecimal longitude,
                         java.math.BigDecimal numericPrice,
                         String sourceType, String searchKeywords) {
        // Departure can precede service. Never assume a closing time for split or unknown hours.
        public LocalTime closesAt() {
            var match = INTERVAL.matcher(Objects.toString(hours, ""));
            if (!match.find()) return null;
            var start = LocalTime.of(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)));
            var end = LocalTime.of(Integer.parseInt(match.group(3)), Integer.parseInt(match.group(4)));
            return match.find() || !end.isAfter(start) ? null : end;
        }

        public boolean isPermanent() {
            return "permanent".equals(sourceType);
        }
    }

    private record Dish(String section, Dtos.Item item) {
        String labels() {
            return plain(section + " " + item.name() + " " + Objects.toString(item.tags(), ""));
        }
        boolean fasting() {
            return (item.dietary() == null || !Boolean.FALSE.equals(item.dietary().vegan()))
                    && POST.matcher(labels()).find();
        }
        boolean veg() {
            return (item.dietary() == null || !Boolean.FALSE.equals(item.dietary().vegetarian()))
                    && (fasting() || VEG.matcher(labels()).find());
        }
    }

    public List<Option> on(LocalDate date) {
        var result = new ArrayList<Option>(options(api.dailyMenus(date)));
        result.addAll(permanentOptions(api.permanentVenueOffers()));
        return result;
    }

    static List<Option> permanentOptions(List<Dtos.PermanentVenueOffer> venues) {
        if (venues == null || venues.isEmpty()) return List.of();
        var result = new ArrayList<Option>(venues.size());
        for (var v : venues) {
            var venue = v.restaurant();
            if (venue == null) continue;
            var price = v.minMainPrice();
            String currency = (v.currency() == null || v.currency().isBlank()) ? "RON" : v.currency();
            String formatted = PublicShareController.formatPrice(price, currency);
            String priceLabel = (formatted == null) ? null : "de la " + formatted;
            String meal = (v.cuisineHighlights() != null && !v.cuisineHighlights().isEmpty())
                    ? "Meniu à la carte · " + String.join(", ", v.cuisineHighlights())
                    : "Meniu à la carte (" + v.totalProductCount() + " preparate)";
            String details = v.featuredDishes().stream()
                    .map(d -> {
                        String dp = PublicShareController.formatPrice(d.price(), d.currency());
                        return dp == null ? d.name() : d.name() + " (" + dp + ")";
                    })
                    .collect(Collectors.joining(" · "));
            String keywords = v.foodDishes().stream()
                    .limit(120)
                    .map(d -> d.name() + " " + d.sectionName())
                    .collect(Collectors.joining(" "));
            String hours = "Meniu permanent";
            boolean budget = price != null && "RON".equalsIgnoreCase(currency)
                    && price.compareTo(java.math.BigDecimal.valueOf(40)) <= 0;
            String fingerprint = AnonymousSessions.hash(String.join("\n",
                    v.menuKey(), "alacarte", venue.key(),
                    venue.name(), Objects.toString(venue.addressLine(), ""), hours, meal, details, Objects.toString(priceLabel, "")));
            result.add(new Option(
                    fingerprint, v.menuKey(), venue.key(), venue.name(), venue.addressLine(), hours,
                    meal, details, priceLabel, budget, v.hasVegetarian(), v.hasVegan(),
                    venue.previewThumbnailUrl(), venue.latitude(), venue.longitude(), price,
                    "permanent", keywords));
        }
        return result;
    }

    public record MealPriceEstimate(java.math.BigDecimal minLunchPrice, String currency, boolean combinedCourses) {}

    /**
     * Estimate the real minimum cost of a full lunch for a daily menu card:
     *  - Ignores standalone sides/desserts/drinks so a 12 lei dessert never qualifies a 49 lei venue for "Max. 40 lei".
     *  - For cafeteria-style menus where soups (Felul 1) and mains (Felul 2) are priced separately,
     *    sums min(soup) + min(main) as the realistic complete lunch cost.
     */
    public static MealPriceEstimate estimateRealLunchPrice(Dtos.DailyMenuCard menu) {
        if (menu == null || menu.sections() == null || menu.sections().isEmpty()) {
            return new MealPriceEstimate(null, menu == null ? "RON" : menu.currency(), false);
        }
        java.math.BigDecimal minSoup = null;
        java.math.BigDecimal minMain = null;
        java.math.BigDecimal minNonSide = null;
        boolean hasStandaloneCombo = false;
        String currency = menu.currency();

        for (var section : menu.sections()) {
            String secPlain = plain(section.name());
            if (SIDE.matcher(secPlain).find()) continue;
            boolean isSoup = SOUP_SECTION.matcher(secPlain).find();
            boolean isMain = MAIN_SECTION.matcher(secPlain).find();
            for (var item : section.items()) {
                if (!item.available() || item.price() == null) continue;
                var p = item.price();
                if (item.currency() != null && !item.currency().isBlank()) currency = item.currency();
                if (COMBO_NAME.matcher(plain(item.name())).find()) {
                    hasStandaloneCombo = true;
                }
                if (minNonSide == null || p.compareTo(minNonSide) < 0) minNonSide = p;
                if (isSoup && (minSoup == null || p.compareTo(minSoup) < 0)) minSoup = p;
                if (isMain && (minMain == null || p.compareTo(minMain) < 0)) minMain = p;
            }
        }
        // Separate-course cafeteria pricing (e.g., Stradale Emerson, Apetit Catering):
        // soup + main priced individually and no explicit combo item already exists.
        if (!hasStandaloneCombo && minSoup != null && minMain != null) {
            return new MealPriceEstimate(minSoup.add(minMain), currency, true);
        }
        if (minNonSide != null) {
            return new MealPriceEstimate(minNonSide, currency, false);
        }
        return new MealPriceEstimate(menu.minPrice(), currency, false);
    }

    static List<Option> options(Dtos.DailyMenusResponse response) {
        var result = new ArrayList<Option>();
        for (var menu : response.menus()) {
            if (response.effectiveDate().getDayOfWeek().getValue() > 5
                    && WEEKDAYS.matcher(plain(menu.servingHours())).find()) continue;
            List<Dish> dishes = menu.sections().stream()
                    .flatMap(s -> s.items().stream().filter(Dtos.Item::available).map(i -> new Dish(s.name(), i)))
                    .toList();
            var priced = dishes.stream().filter(d -> d.item().price() != null).toList();
            if (dishes.isEmpty()) continue;
            // Some publishers attach the complete meal price to a single course.
            // Keep the entire offer together and never present that price as a standalone dish.
            if (priced.size() == 1 && dishes.size() > 1 && dishes.stream().anyMatch(d -> {
                String note = plain(d.item().description());
                return note.contains("meniu complet") || note.contains("inclus in meniul")
                        || plain(d.section()).contains("la alegere");
            })) {
                String details = menu.sections().stream().map(s -> {
                    String items = s.items().stream().filter(Dtos.Item::available)
                            .map(Dtos.Item::name).collect(Collectors.joining(", "));
                    return items.isEmpty() ? "" : s.name() + " — " + items;
                }).filter(s -> !s.isEmpty()).collect(Collectors.joining(" · "));
                result.add(option(menu, "bundle", menu.menuName(), details, priced.getFirst().item(),
                        dishes.stream().allMatch(Dish::veg), dishes.stream().allMatch(Dish::fasting)));
                continue;
            }
            // Cafeteria-style separate-course menus (e.g., Stradale Emerson, Apetit Catering):
            // group soups + mains into one realistic lunch proposal with combined min(soup)+min(main) price.
            var estimate = estimateRealLunchPrice(menu);
            if (estimate.combinedCourses() && estimate.minLunchPrice() != null) {
                String details = menu.sections().stream()
                        .filter(s -> !SIDE.matcher(plain(s.name())).find())
                        .map(s -> {
                            String items = s.items().stream().filter(Dtos.Item::available)
                                    .limit(5)
                                    .map(Dtos.Item::name).collect(Collectors.joining(", "));
                            return items.isEmpty() ? "" : s.name() + ": " + items;
                        }).filter(s -> !s.isEmpty()).collect(Collectors.joining(" · "));
                List<Dish> soups = dishes.stream().filter(d -> SOUP_SECTION.matcher(plain(d.section())).find()).toList();
                List<Dish> mains = dishes.stream().filter(d -> MAIN_SECTION.matcher(plain(d.section())).find()).toList();
                boolean hasVegLunch = soups.stream().anyMatch(Dish::veg) && mains.stream().anyMatch(Dish::veg);
                boolean hasPostLunch = soups.stream().anyMatch(Dish::fasting) && mains.stream().anyMatch(Dish::fasting);
                String combinedPriceLabel = "de la " + PublicShareController.formatPrice(estimate.minLunchPrice(), estimate.currency());
                result.add(optionWithPrice(menu, "cafeteria-bundle",
                        "Meniul zilei (ciorbă + fel principal)", details,
                        estimate.minLunchPrice(), estimate.currency(), combinedPriceLabel,
                        hasVegLunch, hasPostLunch));
                continue;
            }
            for (var dish : dishes) {
                if (SIDE.matcher(plain(dish.section())).find()) continue;
                var item = dish.item();
                result.add(option(menu, item.productKey(), item.name(), item.description(), item,
                        dish.veg(), dish.fasting()));
            }
        }
        return result;
    }

    private static Option option(Dtos.DailyMenuCard menu, String key, String name, String details,
                                 Dtos.Item priceSource, boolean veg, boolean post) {
        var price = priceSource.price();
        String currency = priceSource.currency();
        String priceLabel = PublicShareController.formatPrice(price, currency);
        return optionWithPrice(menu, key, name, details, price, currency, priceLabel, veg, post);
    }

    private static Option optionWithPrice(Dtos.DailyMenuCard menu, String key, String name, String details,
                                          java.math.BigDecimal price, String currency, String priceLabel,
                                          boolean veg, boolean post) {
        var venue = menu.restaurant();
        boolean budget = price != null && "RON".equalsIgnoreCase(currency)
                && price.compareTo(java.math.BigDecimal.valueOf(40)) <= 0;
        // A changed special (including a changed price) requires the organiser to review it.
        String fingerprint = AnonymousSessions.hash(String.join("\n", menu.menuKey(), key, venue.key(),
                venue.name(), venue.addressLine(), menu.servingHours(), name, details, priceLabel));
        return new Option(fingerprint, menu.menuKey(), venue.key(), venue.name(), venue.addressLine(), menu.servingHours(),
                name, details, priceLabel, budget, veg, post,
                venue.previewThumbnailUrl(), venue.latitude(), venue.longitude(), price,
                "daily", "");
    }

    private static String plain(String s) {
        return Normalizer.normalize(Objects.toString(s, ""), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    }
}
