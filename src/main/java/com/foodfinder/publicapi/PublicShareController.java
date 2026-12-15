package com.foodfinder.publicapi;

import com.foodfinder.accounts.AccountModels;
import com.foodfinder.accounts.UserAccountService;
import com.foodfinder.accounts.WebUserSessionHelper;
import com.foodfinder.group.LunchOptions;
import com.foodfinder.group.MealPollService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Public, server-rendered share pages with Open Graph metadata for rich previews
 * on WhatsApp, Telegram, iMessage, and web browsers without the mobile app.
 */
@Controller
public class PublicShareController {

    private static final BigDecimal QUICK_BUDGET_LIMIT = new BigDecimal("40");
    private static final Pattern VEG_OR_POST_TEXT_PATTERN = Pattern.compile(
            "(?:\\bde\\s+post\\b|\\(\\s*post\\s*\\)|-\\s*post\\b|\\bvegan\\w*|\\bvegetarian\\w*|\\bfara\\s+carne\\b)"
    );
    private static final Pattern VEG_OR_POST_TAG_PATTERN = Pattern.compile(
            "(?:^|[,;\\s])(?:de-post|post|vegan|vegetarian)(?:$|[,;\\s])"
    );

    private final PublicApiService service;
    private final String publicBaseUrl;
    private final ObjectProvider<WebUserSessionHelper> webSessionsProvider;
    private final ObjectProvider<UserAccountService> accountServiceProvider;
    private final ObjectProvider<MealPollService> mealPollsProvider;

    public PublicShareController(
            PublicApiService service,
            @Value("${foodfinder.public-base-url:https://food.treloc.com}") String publicBaseUrl,
            ObjectProvider<WebUserSessionHelper> webSessionsProvider,
            ObjectProvider<UserAccountService> accountServiceProvider,
            ObjectProvider<MealPollService> mealPollsProvider) {
        this.service = service;
        this.publicBaseUrl = stripTrailingSlash(publicBaseUrl);
        this.webSessionsProvider = webSessionsProvider;
        this.accountServiceProvider = accountServiceProvider;
        this.mealPollsProvider = mealPollsProvider;
    }

    @GetMapping("/r")
    public String shareCatalogIndex(Model model) {
        List<Dtos.RestaurantSummary> restaurants = service.listRestaurants(null, null, null, 0, 100);
        int totalProducts = restaurants.stream().mapToInt(Dtos.RestaurantSummary::productCount).sum();
        String firstPreview = restaurants.stream()
                .map(Dtos.RestaurantSummary::previewThumbnailUrl)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);

        Set<String> dailyVenueKeys = service.dailyMenus(null).menus().stream()
                .map(Dtos.DailyMenuCard::restaurant)
                .filter(Objects::nonNull)
                .map(Dtos.DailyMenuRestaurant::key)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        long dailyVenueCount = restaurants.stream()
                .filter(r -> dailyVenueKeys.contains(r.key()))
                .count();

        model.addAttribute("restaurants", restaurants);
        model.addAttribute("dailyVenueKeys", dailyVenueKeys);
        model.addAttribute("dailyVenueCount", dailyVenueCount);
        model.addAttribute("totalProducts", totalProducts);
        model.addAttribute("ogTitle", "FoodFinder Cluj · Meniuri și restaurante reale din Cluj-Napoca");
        model.addAttribute("ogDescription", restaurants.size() + " restaurante și " + totalProducts
                + " preparate cu prețuri și ingrediente din Cluj-Napoca.");
        model.addAttribute("ogImageUrl", absoluteUrl(firstPreview));
        model.addAttribute("canonicalUrl", publicBaseUrl + "/r");
        return "public/restaurants-index";
    }

    @GetMapping("/pranz")
    public String shareDailyMenus(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Dtos.DailyMenusResponse resp = service.dailyMenus(date);
        LocalDate effective = resp.effectiveDate();
        String effectiveDateLabel = formatRomanianDate(effective);
        String requestedDateLabel = formatRomanianDate(resp.requestedDate());

        Set<LocalDate> dateChoices = new LinkedHashSet<>(resp.availableDates());
        dateChoices.add(effective);
        List<DatePill> datePills = dateChoices.stream()
                .sorted()
                .map(d -> new DatePill(d.toString(), formatRomanianShortDate(d), d.equals(effective)))
                .toList();

        List<DailyMenuCardView> cards = new ArrayList<>();
        String firstPreview = null;
        int vegCount = 0;
        int under40Count = 0;
        int verifiedCount = 0;
        for (Dtos.DailyMenuCard card : resp.menus()) {
            if (firstPreview == null && card.restaurant() != null && card.restaurant().previewThumbnailUrl() != null) {
                firstPreview = card.restaurant().previewThumbnailUrl();
            }
            Map<String, String> itemPrices = new HashMap<>();
            Map<String, String> itemIngredients = new HashMap<>();
            Map<String, String> itemAllergens = new HashMap<>();
            Set<String> vegItemKeys = new HashSet<>();
            StringBuilder searchBlob = new StringBuilder();
            if (card.restaurant() != null) {
                searchBlob.append(card.restaurant().name()).append(' ');
                if (card.restaurant().addressLine() != null) {
                    searchBlob.append(card.restaurant().addressLine()).append(' ');
                }
            }
            searchBlob.append(card.menuName()).append(' ');
            int dishCount = 0;
            for (Dtos.Section section : card.sections()) {
                searchBlob.append(section.name()).append(' ');
                for (Dtos.Item item : section.items()) {
                    dishCount++;
                    searchBlob.append(item.name()).append(' ');
                    if (item.description() != null) searchBlob.append(item.description()).append(' ');
                    if (item.tags() != null) searchBlob.append(item.tags()).append(' ');
                    if (isVegOrPostItem(item, section.name())) {
                        vegItemKeys.add(item.productKey());
                    }
                    String fp = formatPrice(item.price(), item.currency());
                    if (fp != null) itemPrices.put(item.productKey(), fp);
                    if (item.ingredients() != null && !item.ingredients().isEmpty()) {
                        String ingText = item.ingredients().stream()
                                .map(Dtos.Ingredient::name)
                                .filter(s -> s != null && !s.isBlank())
                                .reduce((a, b) -> a + ", " + b)
                                .orElse("");
                        if (!ingText.isBlank()) {
                            itemIngredients.put(item.productKey(), ingText);
                            searchBlob.append(ingText).append(' ');
                        }
                        String algText = item.ingredients().stream()
                                .filter(i -> i.isAllergen() || (i.allergenCode() != null && !i.allergenCode().isBlank()))
                                .map(i -> (i.allergenCode() != null && !i.allergenCode().isBlank()) ? i.allergenCode() : i.name())
                                .distinct()
                                .reduce((a, b) -> a + ", " + b)
                                .orElse("");
                        if (!algText.isBlank()) {
                            itemAllergens.put(item.productKey(), algText);
                        }
                    }
                }
            }
            boolean hasVegOrPost = !vegItemKeys.isEmpty();
            LunchOptions.MealPriceEstimate lunchEst = LunchOptions.estimateRealLunchPrice(card);
            BigDecimal realLunchMin = lunchEst.minLunchPrice();
            boolean under40Lei = realLunchMin != null && realLunchMin.compareTo(QUICK_BUDGET_LIMIT) <= 0;
            if (hasVegOrPost) vegCount++;
            if (under40Lei) under40Count++;
            if ("VERIFIED_TODAY".equals(card.freshness())) verifiedCount++;
            String priceRangeLabel = formatPriceRange(card.minPrice(), card.maxPrice(), card.currency());
            if (lunchEst.combinedCourses() && realLunchMin != null) {
                String estStr = formatPrice(realLunchMin, lunchEst.currency());
                priceRangeLabel = (priceRangeLabel != null && !priceRangeLabel.equals(estStr))
                        ? "Prânz de la " + estStr + " (" + priceRangeLabel + ")"
                        : "Prânz de la " + estStr;
            }
            String mapsUrl = (card.restaurant() != null
                    && card.restaurant().latitude() != null
                    && card.restaurant().longitude() != null)
                    ? "https://www.google.com/maps/search/?api=1&query="
                    + card.restaurant().latitude().toPlainString() + ","
                    + card.restaurant().longitude().toPlainString()
                    : null;
            cards.add(new DailyMenuCardView(
                    card,
                    freshnessLabel(card, effective),
                    freshnessCssClass(card.freshness()),
                    priceRangeLabel,
                    realLunchMin,
                    mapsUrl,
                    dishCount,
                    searchBlob.toString().toLowerCase(Locale.ROOT),
                    hasVegOrPost,
                    under40Lei,
                    vegItemKeys,
                    itemPrices,
                    itemIngredients,
                    itemAllergens));
        }

        String venueNames = cards.stream()
                .map(c -> c.card().restaurant() == null ? "" : c.card().restaurant().name())
                .filter(s -> !s.isBlank())
                .limit(5)
                .reduce((a, b) -> a + ", " + b)
                .orElse("restaurante din Cluj-Napoca");

        Set<String> dailyVenueKeys = cards.stream()
                .filter(c -> c.card().restaurant() != null && c.card().restaurant().key() != null)
                .map(c -> c.card().restaurant().key())
                .collect(java.util.stream.Collectors.toSet());

        List<Dtos.PermanentVenueOffer> rawPermanent = service.permanentVenueOffers();
        List<PermanentVenueCardView> permanentCards = new ArrayList<>();
        Set<String> allUniqueVenueKeys = new LinkedHashSet<>(dailyVenueKeys);
        int extraPermanentCount = 0;
        for (Dtos.PermanentVenueOffer pv : rawPermanent) {
            if (pv.restaurant() == null) continue;
            String rKey = pv.restaurant().key();
            boolean alsoHasDaily = dailyVenueKeys.contains(rKey);
            allUniqueVenueKeys.add(rKey);
            if (!alsoHasDaily) extraPermanentCount++;
            if (firstPreview == null && pv.restaurant().previewThumbnailUrl() != null) {
                firstPreview = pv.restaurant().previewThumbnailUrl();
            }
            StringBuilder permSearch = new StringBuilder();
            permSearch.append(pv.restaurant().name()).append(' ');
            if (pv.restaurant().addressLine() != null) permSearch.append(pv.restaurant().addressLine()).append(' ');
            for (String h : pv.cuisineHighlights()) permSearch.append(h).append(' ');
            for (Dtos.PermanentDish d : pv.foodDishes()) {
                permSearch.append(d.name()).append(' ').append(d.sectionName()).append(' ');
                if (d.tags() != null) permSearch.append(d.tags()).append(' ');
            }
            boolean hasVegOrPost = pv.hasVegetarian() || pv.hasVegan();
            BigDecimal minMain = pv.minMainPrice();
            boolean under40Lei = minMain != null && minMain.compareTo(QUICK_BUDGET_LIMIT) <= 0;
            if (!alsoHasDaily) {
                if (hasVegOrPost) vegCount++;
                if (under40Lei) under40Count++;
            }
            String formattedMin = formatPrice(minMain, pv.currency());
            String priceLabel = (formattedMin != null) ? "Fel principal de la " + formattedMin : null;
            String shortPriceLabel = (formattedMin != null) ? "de la " + formattedMin : null;
            String mapsUrl = (pv.restaurant().latitude() != null && pv.restaurant().longitude() != null)
                    ? "https://www.google.com/maps/search/?api=1&query="
                    + pv.restaurant().latitude().toPlainString() + ","
                    + pv.restaurant().longitude().toPlainString()
                    : null;
            List<PermanentDishView> featuredViews = pv.featuredDishes().stream()
                    .map(d -> new PermanentDishView(
                            d.productKey(),
                            d.name(),
                            d.sectionName(),
                            formatPrice(d.price(), d.currency()),
                            d.vegetarian() || d.vegan()))
                    .toList();
            permanentCards.add(new PermanentVenueCardView(
                    pv,
                    alsoHasDaily,
                    priceLabel,
                    shortPriceLabel,
                    minMain,
                    mapsUrl,
                    permSearch.toString().toLowerCase(Locale.ROOT),
                    hasVegOrPost,
                    under40Lei,
                    featuredViews));
        }

        long venueCount = dailyVenueKeys.size();
        String venueText = venueCount == 1 ? "1 restaurant" : venueCount + " restaurante";
        String heroSubtitle;
        if (cards.isEmpty() && permanentCards.isEmpty()) {
            heroSubtitle = "Nu sunt meniuri de prânz publicate pentru această zi.";
        } else if (permanentCards.isEmpty()) {
            heroSubtitle = venueText + " cu oferte de prânz";
        } else if (cards.isEmpty()) {
            heroSubtitle = permanentCards.size() + " restaurante à la carte în Cluj-Napoca";
        } else if (extraPermanentCount > 0) {
            heroSubtitle = venueText + " cu oferte de prânz · +" + extraPermanentCount + " à la carte";
        } else {
            heroSubtitle = venueText + " cu oferte de prânz și meniu permanent";
        }

        model.addAttribute("venueText", venueText);
        model.addAttribute("heroSubtitle", heroSubtitle);
        model.addAttribute("dailyVenueCount", venueCount);
        model.addAttribute("permanentVenueCount", permanentCards.size());
        model.addAttribute("totalUniqueVenueCount", allUniqueVenueKeys.size());
        model.addAttribute("permanentCards", permanentCards);
        model.addAttribute("alacarteIndexJson", buildAlacarteIndexJson(rawPermanent));
        model.addAttribute("canPlan", !effective.isBefore(PublicApiService.todayBucharest())
                && !effective.isAfter(PublicApiService.todayBucharest().plusDays(6)));
        String ogTitle = cards.isEmpty()
                ? "Meniul zilei Cluj · " + effectiveDateLabel
                : "Meniul zilei Cluj · " + effectiveDateLabel + " (" + venueText + ")";
        String ogDescription = cards.isEmpty()
                ? "Meniurile de prânz actualizate din Cluj-Napoca pe FoodFinder."
                : "Prânz în Cluj-Napoca: " + venueNames + " — prețuri, ingrediente și intervale de servire.";
        String canonicalUrl = (date != null)
                ? publicBaseUrl + "/pranz?date=" + date
                : publicBaseUrl + "/pranz";

        model.addAttribute("cards", cards);
        model.addAttribute("vegCount", vegCount);
        model.addAttribute("under40Count", under40Count);
        model.addAttribute("verifiedCount", verifiedCount);
        model.addAttribute("datePills", datePills);
        model.addAttribute("effectiveDate", effective.toString());
        model.addAttribute("effectiveDateLabel", effectiveDateLabel);
        model.addAttribute("requestedDateLabel", requestedDateLabel);
        model.addAttribute("nextWeekdayFallback", resp.nextWeekdayFallback());
        model.addAttribute("appDeepLink", "foodfinder://pranz");
        model.addAttribute("ogTitle", ogTitle);
        model.addAttribute("ogDescription", ogDescription);
        model.addAttribute("ogImageUrl", absoluteUrl(firstPreview));
        model.addAttribute("canonicalUrl", canonicalUrl);

        AccountModels.AuthenticatedUser accountUser =
                model.getAttribute("accountUser") instanceof AccountModels.AuthenticatedUser existing
                        ? existing
                        : null;
        if (accountUser == null && !model.containsAttribute("accountUser")) {
            WebUserSessionHelper webSessions = webSessionsProvider.getIfAvailable();
            accountUser = webSessions == null ? null : webSessions.currentUser(request).orElse(null);
            model.addAttribute("accountUser", accountUser);
        }
        AccountModels.TasteHintsDto accountTaste = null;
        long activePollCount = model.getAttribute("activePollCount") instanceof Number n ? n.longValue() : 0L;
        if (accountUser != null) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            UserAccountService accSvc = accountServiceProvider.getIfAvailable();
            if (accSvc != null) {
                accountTaste = accSvc.loadTasteHints(accountUser.userId());
            }
            if (!model.containsAttribute("activePollCount")) {
                MealPollService pollSvc = mealPollsProvider.getIfAvailable();
                if (pollSvc != null) {
                    activePollCount = pollSvc.listUserPolls(accountUser.userId()).stream()
                            .filter(p -> !p.departed() && p.winnerKey() == null)
                            .count();
                }
            }
        }
        model.addAttribute("accountTaste", accountTaste);
        model.addAttribute("activePollCount", activePollCount);
        return "public/daily-menus";
    }

    @GetMapping("/p/{productKey}")
    public String shareDish(@PathVariable String productKey, Model model, HttpServletResponse response) {
        Dtos.ProductDetail dish;
        try {
            dish = service.productDetail(productKey);
        } catch (NoSuchElementException ex) {
            response.setStatus(HttpStatus.NOT_FOUND.value());
            model.addAttribute("title", "Preparatul nu a fost găsit");
            model.addAttribute("message", "Acest preparat nu mai este disponibil în meniul activ sau link-ul nu este valid.");
            return "public/share-not-found";
        }

        Dtos.RestaurantDetail restaurant = null;
        if (dish.restaurant() != null && dish.restaurant().key() != null) {
            try {
                restaurant = service.restaurantDetail(dish.restaurant().key());
            } catch (NoSuchElementException ignored) {
                // Keep dish page working even if restaurant metadata cannot be expanded.
            }
        }

        Dtos.MenuAppearance primaryAppearance = dish.menuAppearances().stream()
                .filter(Dtos.MenuAppearance::available)
                .findFirst()
                .orElse(dish.menuAppearances().isEmpty() ? null : dish.menuAppearances().get(0));
        String priceLabel = primaryAppearance == null ? null : formatPrice(primaryAppearance.price(), primaryAppearance.currency());
        String weightLabel = formatWeight(dish.weight(), dish.weightGrams());

        String photoPath = dish.photos().stream()
                .filter(Dtos.Photo::primary)
                .map(Dtos.Photo::url)
                .filter(Objects::nonNull)
                .findFirst()
                .orElseGet(() -> dish.photos().stream()
                        .map(Dtos.Photo::url)
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(dish.primaryPhotoThumbnailUrl()));
        String ogImagePath = photoPath != null ? photoPath : (restaurant != null ? restaurant.primaryPhotoUrl() : null);

        String restaurantName = dish.restaurant() != null ? dish.restaurant().name() : "";
        String ogTitle = buildDishOgTitle(dish.name(), priceLabel, restaurantName);
        String ogDescription = buildDishOgDescription(dish, restaurantName, weightLabel);
        String canonicalUrl = publicBaseUrl + "/p/" + encodeSegment(dish.key());
        String ogImageUrl = absoluteUrl(ogImagePath);
        String appDeepLink = "foodfinder://p/" + encodeSegment(dish.key());
        String mapsUrl = buildMapsUrl(restaurant);

        List<String> allergenLabels = dish.ingredients().stream()
                .filter(i -> i.isAllergen() || (i.allergenCode() != null && !i.allergenCode().isBlank()))
                .map(i -> (i.allergenCode() != null && !i.allergenCode().isBlank()) ? i.allergenCode() : i.name())
                .distinct()
                .toList();

        String groupInviteUrl = (dish.restaurant() != null && dish.restaurant().key() != null && !dish.restaurant().key().isBlank())
                ? "/grup/nou?local=" + encodeSegment(dish.restaurant().key())
                : null;

        model.addAttribute("dish", dish);
        model.addAttribute("restaurant", restaurant);
        model.addAttribute("priceLabel", priceLabel);
        model.addAttribute("weightLabel", weightLabel);
        model.addAttribute("sectionName", primaryAppearance != null ? primaryAppearance.section() : null);
        model.addAttribute("photoUrl", photoPath);
        model.addAttribute("allergenLabels", allergenLabels);
        model.addAttribute("mapsUrl", mapsUrl);
        model.addAttribute("groupInviteUrl", groupInviteUrl);
        model.addAttribute("appDeepLink", appDeepLink);
        model.addAttribute("ogTitle", ogTitle);
        model.addAttribute("ogDescription", ogDescription);
        model.addAttribute("ogImageUrl", ogImageUrl);
        model.addAttribute("canonicalUrl", canonicalUrl);
        return "public/dish-share";
    }

    @GetMapping("/r/{restaurantKey}")
    public String shareRestaurant(
            @PathVariable String restaurantKey,
            @RequestParam(name = "dish", required = false) String dishKey,
            Model model,
            HttpServletResponse response) {
        Dtos.RestaurantDetail restaurant;
        try {
            restaurant = service.restaurantDetail(restaurantKey);
        } catch (NoSuchElementException ex) {
            response.setStatus(HttpStatus.NOT_FOUND.value());
            model.addAttribute("title", "Restaurantul nu a fost găsit");
            model.addAttribute("message", "Acest restaurant nu este disponibil în catalogul activ sau link-ul nu este valid.");
            return "public/share-not-found";
        }

        List<Dtos.MenuDetail> menuDetails = restaurant.menus().stream()
                .map(m -> {
                    try {
                        return service.menuDetail(m.key());
                    } catch (NoSuchElementException ignored) {
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .toList();

        Dtos.Item highlightedDish = null;
        if (dishKey != null && !dishKey.isBlank()) {
            String needle = dishKey.trim();
            for (Dtos.MenuDetail menu : menuDetails) {
                for (Dtos.Section section : menu.sections()) {
                    for (Dtos.Item item : section.items()) {
                        if (needle.equalsIgnoreCase(item.productKey())) {
                            highlightedDish = item;
                            break;
                        }
                    }
                    if (highlightedDish != null) break;
                }
                if (highlightedDish != null) break;
            }
        }

        String highlightedPrice = highlightedDish == null ? null : formatPrice(highlightedDish.price(), highlightedDish.currency());
        String ogTitle;
        String ogDescription;
        String ogImagePath;
        String canonicalUrl;
        String appDeepLink;

        if (highlightedDish != null) {
            ogTitle = buildDishOgTitle(highlightedDish.name(), highlightedPrice, restaurant.name());
            ogDescription = highlightedDish.description() != null && !highlightedDish.description().isBlank()
                    ? highlightedDish.description().trim()
                    : "Preparat din meniul " + restaurant.name() + " (" + nonBlankOr(restaurant.city(), "Cluj-Napoca") + ").";
            ogImagePath = highlightedDish.image() != null && highlightedDish.image().url() != null
                    ? highlightedDish.image().url()
                    : restaurant.primaryPhotoUrl();
            canonicalUrl = publicBaseUrl + "/r/" + encodeSegment(restaurant.key()) + "?dish=" + encodeSegment(highlightedDish.productKey());
            appDeepLink = "foodfinder://r/" + encodeSegment(restaurant.key()) + "?dish=" + encodeSegment(highlightedDish.productKey());
        } else {
            String city = nonBlankOr(restaurant.city(), "Cluj-Napoca");
            ogTitle = restaurant.name() + " · Meniu în " + city;
            StringBuilder desc = new StringBuilder();
            if (restaurant.productCount() > 0) {
                desc.append(restaurant.productCount()).append(" preparate în meniu");
            }
            if (restaurant.addressLine() != null && !restaurant.addressLine().isBlank()) {
                if (!desc.isEmpty()) desc.append(" · ");
                desc.append(restaurant.addressLine().trim());
            }
            if (desc.isEmpty()) {
                desc.append("Vezi meniul complet din ").append(city).append(" pe FoodFinder.");
            }
            ogDescription = desc.toString();
            ogImagePath = restaurant.primaryPhotoUrl() != null
                    ? restaurant.primaryPhotoUrl()
                    : firstMenuPhotoPath(menuDetails);
            canonicalUrl = publicBaseUrl + "/r/" + encodeSegment(restaurant.key());
            appDeepLink = "foodfinder://r/" + encodeSegment(restaurant.key());
        }

        Map<String, String> menuTypeByKey = new HashMap<>();
        for (Dtos.MenuSummary summary : restaurant.menus()) {
            if (summary.key() != null && summary.type() != null) {
                menuTypeByKey.put(summary.key(), summary.type());
            }
        }

        List<RestaurantSectionView> dailySections = new ArrayList<>();
        List<RestaurantSectionView> foodSections = new ArrayList<>();
        List<RestaurantSectionView> drinkSections = new ArrayList<>();
        Map<String, String> itemPrices = new HashMap<>();
        Map<String, String> itemSearchText = new HashMap<>();
        Set<String> usedAnchors = new HashSet<>();
        int totalItemCount = 0;
        boolean multipleMenus = menuDetails.size() > 1;

        for (Dtos.MenuDetail menu : menuDetails) {
            String menuType = menuTypeByKey.get(menu.key());
            boolean isDailyMenu = isDailyOrWeeklyMenu(menuType, menu.name());
            boolean menuLooksLikeDrinks = PublicApiService.isDrinkSection(menu.name());
            for (Dtos.Section section : menu.sections()) {
                if (section.items() == null || section.items().isEmpty()) continue;
                String displayTitle = resolveSectionTitle(section.name(), menu.name());
                boolean isDrink = !isDailyMenu && (menuLooksLikeDrinks || PublicApiService.isDrinkSection(section.name()));
                String anchorId = uniqueAnchorId(displayTitle, usedAnchors);
                String menuBadge = isDailyMenu
                        ? "Meniul zilei"
                        : (multipleMenus && menu.name() != null && !menu.name().equalsIgnoreCase(displayTitle) ? menu.name() : null);

                for (Dtos.Item item : section.items()) {
                    totalItemCount++;
                    String formatted = formatPrice(item.price(), item.currency());
                    if (formatted != null) {
                        itemPrices.putIfAbsent(item.productKey(), formatted);
                    }
                    StringBuilder blob = new StringBuilder();
                    blob.append(displayTitle).append(' ');
                    if (item.name() != null) blob.append(item.name()).append(' ');
                    if (item.description() != null) blob.append(item.description()).append(' ');
                    if (item.tags() != null) blob.append(item.tags()).append(' ');
                    if (item.ingredients() != null) {
                        for (Dtos.Ingredient ing : item.ingredients()) {
                            if (ing.name() != null) blob.append(ing.name()).append(' ');
                        }
                    }
                    itemSearchText.put(item.productKey(), normalizeAscii(blob.toString()));
                }

                RestaurantSectionView view = new RestaurantSectionView(
                        anchorId, displayTitle, menuBadge, isDailyMenu, isDrink, section.items());
                if (isDailyMenu) {
                    dailySections.add(view);
                } else if (isDrink) {
                    drinkSections.add(view);
                } else {
                    foodSections.add(view);
                }
            }
        }

        List<RestaurantSectionView> orderedSections = new ArrayList<>(
                dailySections.size() + foodSections.size() + drinkSections.size());
        orderedSections.addAll(dailySections);
        orderedSections.addAll(foodSections);
        orderedSections.addAll(drinkSections);

        model.addAttribute("restaurant", restaurant);
        model.addAttribute("menuDetails", menuDetails);
        model.addAttribute("menuSections", orderedSections);
        model.addAttribute("foodSectionCount", dailySections.size() + foodSections.size());
        model.addAttribute("drinkSectionCount", drinkSections.size());
        model.addAttribute("totalItemCount", totalItemCount);
        model.addAttribute("itemPrices", itemPrices);
        model.addAttribute("itemSearchText", itemSearchText);
        model.addAttribute("highlightedDish", highlightedDish);
        model.addAttribute("highlightedPrice", highlightedPrice);
        model.addAttribute("mapsUrl", buildMapsUrl(restaurant));
        model.addAttribute("groupInviteUrl", "/grup/nou?local=" + encodeSegment(restaurant.key()));
        model.addAttribute("appDeepLink", appDeepLink);
        model.addAttribute("ogTitle", ogTitle);
        model.addAttribute("ogDescription", ogDescription);
        model.addAttribute("ogImageUrl", absoluteUrl(ogImagePath));
        model.addAttribute("canonicalUrl", canonicalUrl);
        return "public/restaurant-share";
    }

    private static String firstMenuPhotoPath(List<Dtos.MenuDetail> menuDetails) {
        for (Dtos.MenuDetail menu : menuDetails) {
            for (Dtos.Section section : menu.sections()) {
                for (Dtos.Item item : section.items()) {
                    if (item.image() != null && item.image().url() != null && !item.image().url().isBlank()) {
                        return item.image().url();
                    }
                }
            }
        }
        return null;
    }

    private static String buildDishOgTitle(String dishName, String priceLabel, String restaurantName) {
        StringBuilder sb = new StringBuilder();
        sb.append(dishName == null ? "Preparat" : dishName.trim());
        if (priceLabel != null && !priceLabel.isBlank()) {
            sb.append(" · ").append(priceLabel);
        }
        if (restaurantName != null && !restaurantName.isBlank()) {
            sb.append(" @ ").append(restaurantName.trim());
        }
        return sb.toString();
    }

    private static String buildDishOgDescription(Dtos.ProductDetail dish, String restaurantName, String weightLabel) {
        if (dish.description() != null && !dish.description().isBlank()) {
            String trimmed = dish.description().trim();
            return trimmed.length() > 180 ? trimmed.substring(0, 177) + "…" : trimmed;
        }
        if (!dish.ingredients().isEmpty()) {
            String ing = dish.ingredients().stream()
                    .limit(8)
                    .map(Dtos.Ingredient::name)
                    .filter(s -> s != null && !s.isBlank())
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            if (!ing.isBlank()) {
                return "Ingrediente: " + ing;
            }
        }
        StringBuilder fallback = new StringBuilder("Preparat din Cluj-Napoca");
        if (restaurantName != null && !restaurantName.isBlank()) {
            fallback.append(" la ").append(restaurantName);
        }
        if (weightLabel != null && !weightLabel.isBlank()) {
            fallback.append(" (").append(weightLabel).append(")");
        }
        return fallback.append(".").toString();
    }

    public static String formatPrice(BigDecimal price, String currency) {
        if (price == null) return null;
        BigDecimal scaled = price.stripTrailingZeros();
        String number = scaled.scale() <= 0
                ? scaled.setScale(0, RoundingMode.HALF_UP).toPlainString()
                : price.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',');
        String unit = (currency == null || currency.isBlank() || "RON".equalsIgnoreCase(currency)) ? "lei" : currency.trim();
        return number + " " + unit;
    }

    private static String formatWeight(String weightText, Integer weightGrams) {
        if (weightText != null && !weightText.isBlank()) return weightText.trim();
        if (weightGrams != null && weightGrams > 0) return weightGrams + " g";
        return null;
    }

    private static String buildMapsUrl(Dtos.RestaurantDetail restaurant) {
        if (restaurant == null || restaurant.latitude() == null || restaurant.longitude() == null) return null;
        return "https://www.google.com/maps/search/?api=1&query="
                + restaurant.latitude().toPlainString() + "," + restaurant.longitude().toPlainString();
    }

    private String absoluteUrl(String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isBlank()) return null;
        if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) return pathOrUrl;
        return publicBaseUrl + (pathOrUrl.startsWith("/") ? pathOrUrl : "/" + pathOrUrl);
    }

    private static String encodeSegment(String raw) {
        return URLEncoder.encode(raw == null ? "" : raw, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String stripTrailingSlash(String url) {
        if (url == null || url.isBlank()) return "https://food.treloc.com";
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String nonBlankOr(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String freshnessLabel(Dtos.DailyMenuCard card, LocalDate effective) {
        String freshness = card == null ? null : card.freshness();
        if ("VERIFIED_TODAY".equals(freshness)) {
            if (card.updatedAt() != null && !card.updatedAt().equals(java.time.Instant.EPOCH)) {
                var zdt = card.updatedAt().atZone(PublicApiService.BUCHAREST_ZONE);
                String hhmm = String.format(Locale.ROOT, "%02d:%02d", zdt.getHour(), zdt.getMinute());
                if (zdt.toLocalDate().equals(PublicApiService.todayBucharest())) {
                    return "✓ Verificat azi la " + hhmm;
                }
                return "✓ Verificat " + formatRomanianShortDate(zdt.toLocalDate()) + " · " + hhmm;
            }
            return "✓ Verificat azi";
        }
        if ("WEEKLY_SCHEDULE".equals(freshness)) {
            if (effective != null) {
                String[] days = {"luni", "marți", "miercuri", "joi", "vineri", "sâmbătă", "duminică"};
                return "↻ Meniu săptămânal · valabil " + days[effective.getDayOfWeek().getValue() - 1];
            }
            return "↻ Meniu săptămânal";
        }
        if ("FIXED_LUNCH".equals(freshness)) {
            boolean hasHours = card.servingHours() != null && !card.servingHours().isBlank();
            return hasHours ? "◷ Prânz fix" : "◷ Prânz fix · program neconfirmat";
        }
        return "Meniul zilei";
    }

    private static String freshnessCssClass(String freshness) {
        if ("VERIFIED_TODAY".equals(freshness)) return "badge-verified";
        if ("WEEKLY_SCHEDULE".equals(freshness)) return "badge-weekly";
        return "badge-fixed";
    }

    private static String formatPriceRange(BigDecimal min, BigDecimal max, String currency) {
        if (min == null) return null;
        if (max == null || min.compareTo(max) == 0) {
            return formatPrice(min, currency);
        }
        String minNum = formatPriceNumber(min);
        String maxNum = formatPriceNumber(max);
        String unit = (currency == null || currency.isBlank() || "RON".equalsIgnoreCase(currency)) ? "lei" : currency.trim();
        return minNum + "–" + maxNum + " " + unit;
    }

    private static String formatPriceNumber(BigDecimal price) {
        BigDecimal scaled = price.stripTrailingZeros();
        return scaled.scale() <= 0
                ? scaled.setScale(0, RoundingMode.HALF_UP).toPlainString()
                : price.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',');
    }

    private static String formatRomanianDate(LocalDate date) {
        if (date == null) return "";
        String[] days = {"Luni", "Marți", "Miercuri", "Joi", "Vineri", "Sâmbătă", "Duminică"};
        String[] months = {"ian", "feb", "mar", "apr", "mai", "iun", "iul", "aug", "sep", "oct", "nov", "dec"};
        return days[date.getDayOfWeek().getValue() - 1] + ", " + date.getDayOfMonth() + " " + months[date.getMonthValue() - 1];
    }

    private static String formatRomanianShortDate(LocalDate date) {
        if (date == null) return "";
        String[] days = {"Lu", "Ma", "Mi", "Jo", "Vi", "Sâ", "Du"};
        String[] months = {"ian", "feb", "mar", "apr", "mai", "iun", "iul", "aug", "sep", "oct", "nov", "dec"};
        return days[date.getDayOfWeek().getValue() - 1] + " " + date.getDayOfMonth() + " " + months[date.getMonthValue() - 1];
    }

    static boolean isVegOrPostItem(Dtos.Item item, String sectionName) {
        if (item == null) return false;
        if (item.tags() != null && !item.tags().isBlank()) {
            if (VEG_OR_POST_TAG_PATTERN.matcher(normalizeAscii(item.tags())).find()) {
                return true;
            }
        }
        StringBuilder combined = new StringBuilder();
        if (item.name() != null) combined.append(item.name()).append(' ');
        if (item.description() != null) combined.append(item.description()).append(' ');
        if (sectionName != null) combined.append(sectionName);
        return VEG_OR_POST_TEXT_PATTERN.matcher(normalizeAscii(combined.toString())).find();
    }

    private static String normalizeAscii(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char ch = decomposed.charAt(i);
            if (Character.getType(ch) != Character.NON_SPACING_MARK) {
                sb.append(Character.toLowerCase(ch));
            }
        }
        return sb.toString();
    }

    private static String buildAlacarteIndexJson(List<Dtos.PermanentVenueOffer> offers) {
        if (offers == null || offers.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder(4096);
        sb.append('{');
        boolean firstVenue = true;
        for (Dtos.PermanentVenueOffer v : offers) {
            if (v.restaurant() == null || v.restaurant().key() == null) continue;
            if (!firstVenue) sb.append(',');
            firstVenue = false;
            appendJsonString(sb, v.restaurant().key());
            sb.append(":[");
            boolean firstDish = true;
            int count = 0;
            for (Dtos.PermanentDish d : v.foodDishes()) {
                if (count >= 90) break;
                if (!firstDish) sb.append(',');
                firstDish = false;
                count++;
                sb.append("{\"k\":");
                appendJsonString(sb, d.productKey());
                sb.append(",\"n\":");
                appendJsonString(sb, d.name());
                sb.append(",\"s\":");
                appendJsonString(sb, d.sectionName());
                sb.append(",\"p\":");
                sb.append(d.price() == null ? "null" : d.price().stripTrailingZeros().toPlainString());
                sb.append(",\"pr\":");
                appendJsonString(sb, formatPrice(d.price(), d.currency()));
                sb.append(",\"v\":");
                sb.append(d.vegetarian() || d.vegan());
                sb.append(",\"m\":");
                sb.append(d.mainCourse());
                sb.append('}');
            }
            sb.append(']');
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '<' -> sb.append("\\u003c");
                case '>' -> sb.append("\\u003e");
                case '&' -> sb.append("\\u0026");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static boolean isDailyOrWeeklyMenu(String menuType, String menuName) {
        if ("DAILY".equalsIgnoreCase(menuType) || "WEEKLY".equalsIgnoreCase(menuType)) {
            return true;
        }
        String norm = normalizeAscii(menuName);
        return norm.contains("meniul zilei") || norm.contains("business lunch") || norm.contains("oferta zilei");
    }

    private static String resolveSectionTitle(String sectionName, String menuName) {
        String s = sectionName == null ? "" : sectionName.trim();
        String normS = normalizeAscii(s);
        if (s.isEmpty() || "meniu".equals(normS) || "menu".equals(normS) || "general".equals(normS)) {
            return (menuName != null && !menuName.isBlank()) ? menuName.trim() : "Meniu";
        }
        return s;
    }

    private static String uniqueAnchorId(String title, Set<String> used) {
        String ascii = normalizeAscii(title).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        String base = "sec-" + (ascii.isEmpty() ? "meniu" : ascii);
        String candidate = base;
        int idx = 2;
        while (!used.add(candidate)) {
            candidate = base + "-" + idx++;
        }
        return candidate;
    }

    public record RestaurantSectionView(
            String anchorId,
            String title,
            String menuBadge,
            boolean dailyMenu,
            boolean drinkSection,
            List<Dtos.Item> items) {
    }

    public record DatePill(String isoDate, String label, boolean selected) {
    }

    public record PermanentDishView(
            String productKey,
            String name,
            String sectionName,
            String priceLabel,
            boolean vegOrPost) {
    }

    public record PermanentVenueCardView(
            Dtos.PermanentVenueOffer offer,
            boolean alsoHasDaily,
            String priceLabel,
            String shortPriceLabel,
            BigDecimal minMainPrice,
            String mapsUrl,
            String searchBlob,
            boolean hasVegOrPost,
            boolean under40Lei,
            List<PermanentDishView> featuredDishes) {
    }

    public record DailyMenuCardView(
            Dtos.DailyMenuCard card,
            String freshnessLabel,
            String freshnessClass,
            String priceRangeLabel,
            BigDecimal realLunchMinPrice,
            String mapsUrl,
            int dishCount,
            String searchBlob,
            boolean hasVegOrPost,
            boolean under40Lei,
            Set<String> vegItemKeys,
            Map<String, String> itemPrices,
            Map<String, String> itemIngredients,
            Map<String, String> itemAllergens) {
    }
}
