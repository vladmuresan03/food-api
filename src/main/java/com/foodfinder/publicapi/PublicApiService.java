package com.foodfinder.publicapi;

import com.foodfinder.menu.Menu;
import com.foodfinder.menu.MenuFreshness;
import com.foodfinder.menu.MenuItem;
import com.foodfinder.menu.MenuItemRepository;
import com.foodfinder.menu.MenuRepository;
import com.foodfinder.menu.MenuStatus;
import com.foodfinder.menu.MenuType;
import com.foodfinder.photo.Photo;
import com.foodfinder.photo.PhotoRepository;
import com.foodfinder.photo.PhotoSourceType;
import com.foodfinder.photo.PhotoStatus;
import com.foodfinder.product.DietaryClassifier;
import com.foodfinder.product.Product;
import com.foodfinder.product.ProductStatus;
import com.foodfinder.product.ProductIngredient;
import com.foodfinder.product.ProductIngredientRepository;
import com.foodfinder.product.ProductNutrition;
import com.foodfinder.product.ProductNutritionRepository;
import com.foodfinder.product.ProductRepository;
import com.foodfinder.restaurant.Restaurant;
import com.foodfinder.restaurant.RestaurantRepository;
import com.foodfinder.restaurant.RestaurantStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Read-side service for the public API. Composes data from multiple
 * repositories into the DTO shapes consumed by the public controller.
 */
@Service
public class PublicApiService {

    public static final ZoneId BUCHAREST_ZONE = ZoneId.of("Europe/Bucharest");

    private final RestaurantRepository restaurants;
    private final MenuRepository menus;
    private final MenuItemRepository menuItems;
    private final ProductRepository products;
    private final ProductNutritionRepository nutritions;
    private final ProductIngredientRepository ingredients;
    private final PhotoRepository photos;

    public PublicApiService(RestaurantRepository restaurants, MenuRepository menus,
            MenuItemRepository menuItems, ProductRepository products,
            ProductNutritionRepository nutritions,
            ProductIngredientRepository ingredients,
            PhotoRepository photos) {
        this.restaurants = restaurants;
        this.menus = menus;
        this.menuItems = menuItems;
        this.products = products;
        this.nutritions = nutritions;
        this.ingredients = ingredients;
        this.photos = photos;
    }

    public List<Dtos.RestaurantSummary> listRestaurants(String q, String city,
            RestaurantStatus status, int page, int size) {
        // For the public list we default to ACTIVE only.
        if (status != null && status != RestaurantStatus.ACTIVE)
            return List.of();
        RestaurantStatus effective = RestaurantStatus.ACTIVE;
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        String needle = (q == null) ? "" : q.trim().toLowerCase();
        String cityFilter = (city == null || city.isBlank()) ? null : city;

        // Filter first, paginate after — paginating before means pages can
        // be sparse or empty when a filter narrows the result.
        List<Restaurant> matched = restaurants.findAll().stream()
                .filter(r -> r.getStatus() == effective)
                .filter(r -> cityFilter == null || cityFilter.equalsIgnoreCase(r.getCity()))
                .filter(r -> needle.isEmpty()
                        || r.getName().toLowerCase().contains(needle)
                        || r.getRestaurantKey().toLowerCase().contains(needle))
                .sorted(Comparator.comparing(Restaurant::getName, String.CASE_INSENSITIVE_ORDER))
                .skip((long) safePage * safeSize)
                .limit(safeSize)
                .toList();

        if (matched.isEmpty())
            return List.of();

        // Batch-compute preview photos and active published product counts (zero N+1).
        java.util.Set<Long> matchedIds = matched.stream().map(Restaurant::getId)
                .collect(java.util.stream.Collectors.toSet());
        java.util.Map<Long, String> previewThumbByRestaurant = new java.util.HashMap<>();
        java.util.Map<Long, Integer> previewRankByRestaurant = new java.util.HashMap<>();
        for (Photo ph : photos.findAll()) {
            if (ph.getStatus() != PhotoStatus.ACTIVE || !matchedIds.contains(ph.getRestaurantId()))
                continue;
            int rank = (ph.getProductId() == null && ph.isPrimaryPhoto()) ? 0
                    : (ph.getProductId() == null) ? 1
                            : (ph.isPrimaryPhoto() && ph.getSourceType() != PhotoSourceType.USER_CONTRIBUTED) ? 2
                                    : (ph.getSourceType() != PhotoSourceType.USER_CONTRIBUTED) ? 3 : 4;
            Integer existingRank = previewRankByRestaurant.get(ph.getRestaurantId());
            if (existingRank == null || rank < existingRank) {
                previewRankByRestaurant.put(ph.getRestaurantId(), rank);
                previewThumbByRestaurant.put(ph.getRestaurantId(), thumbnailUrl(ph.getPhotoKey()));
            }
        }

        LocalDate today = todayBucharest();
        java.util.Set<Long> publishedMenuIds = menus.findAll().stream()
                .filter(m -> m.getStatus() == MenuStatus.PUBLISHED
                        && matchedIds.contains(m.getRestaurantId())
                        && !isMenuExpiredOn(m, today))
                .map(Menu::getId)
                .collect(java.util.stream.Collectors.toSet());
        java.util.Set<Long> publishedProductIds = menuItems.findAll().stream()
                .filter(mi -> publishedMenuIds.contains(mi.getMenuId()))
                .map(MenuItem::getProductId)
                .collect(java.util.stream.Collectors.toSet());
        java.util.Map<Long, Integer> productCountByRestaurant = new java.util.HashMap<>();
        for (Product p : products.findAll()) {
            if (p.getStatus() == ProductStatus.ACTIVE
                    && matchedIds.contains(p.getRestaurantId())
                    && publishedProductIds.contains(p.getId())) {
                productCountByRestaurant.merge(p.getRestaurantId(), 1, Integer::sum);
            }
        }

        return matched.stream()
                .map(r -> new Dtos.RestaurantSummary(
                        r.getRestaurantKey(), r.getName(), r.getAddressLine(), r.getCity(),
                        r.getLatitude(), r.getLongitude(),
                        r.getStatus().name(), r.getUpdatedAt(),
                        previewThumbByRestaurant.get(r.getId()),
                        productCountByRestaurant.getOrDefault(r.getId(), 0)))
                .toList();
    }

    public Dtos.RestaurantDetail restaurantDetail(String key) {
        Restaurant r = restaurants.findByRestaurantKey(key)
                .filter(candidate -> candidate.getStatus() == RestaurantStatus.ACTIVE)
                .orElseThrow(() -> new NoSuchElementException("Restaurant not found: " + key));
        Photo primary = photos
                .findFirstByRestaurantIdAndProductIdIsNullAndPrimaryPhotoTrue(r.getId())
                .orElse(null);
        long productCount = products.findByRestaurantId(r.getId()).stream().filter(this::nonExpiredPublicProduct)
                .count();
        List<Menu> visibleMenus = visibleRestaurantMenus(r.getId(), todayBucharest());
        List<Dtos.MenuSummary> menuDtos = visibleMenus.stream()
                .sorted(Comparator.comparing(Menu::getName, String.CASE_INSENSITIVE_ORDER))
                .map(m -> new Dtos.MenuSummary(
                        m.getMenuKey(), m.getName(),
                        m.getMenuType() == null ? null : m.getMenuType().name(),
                        m.getValidFrom(), m.getValidTo()))
                .toList();
        return new Dtos.RestaurantDetail(
                r.getRestaurantKey(), r.getName(), r.getWebsiteUrl(), r.getAddressLine(), r.getCity(),
                r.getLatitude(), r.getLongitude(),
                r.getStatus().name(),
                primary == null ? null : photoContentUrl(primary.getPhotoKey()),
                primary == null ? null : thumbnailUrl(primary.getPhotoKey()),
                (int) productCount,
                menuDtos);
    }

    public List<Dtos.MenuSummary> listRestaurantMenus(String restaurantKey) {
        Restaurant r = restaurants.findByRestaurantKey(restaurantKey)
                .filter(candidate -> candidate.getStatus() == RestaurantStatus.ACTIVE)
                .orElseThrow(() -> new NoSuchElementException("Restaurant not found: " + restaurantKey));
        return visibleRestaurantMenus(r.getId(), todayBucharest()).stream()
                .sorted(Comparator.comparing(Menu::getName, String.CASE_INSENSITIVE_ORDER))
                .map(m -> new Dtos.MenuSummary(
                        m.getMenuKey(), m.getName(),
                        m.getMenuType() == null ? null : m.getMenuType().name(),
                        m.getValidFrom(), m.getValidTo()))
                .toList();
    }

    public Dtos.MenuDetail menuDetail(String menuKey) {
        Menu menu = menus.findByMenuKey(menuKey)
                .orElseThrow(() -> new NoSuchElementException("Menu not found: " + menuKey));
        if (menu.getStatus() != MenuStatus.PUBLISHED) {
            throw new NoSuchElementException("Menu not published: " + menuKey);
        }
        if (isMenuExpiredOn(menu, todayBucharest())) {
            throw new NoSuchElementException("Menu expired: " + menuKey);
        }
        Restaurant r = restaurants.findById(menu.getRestaurantId())
                .orElseThrow(() -> new NoSuchElementException("Restaurant gone: " + menu.getRestaurantId()));
        if (r.getStatus() != RestaurantStatus.ACTIVE)
            throw new NoSuchElementException("Restaurant not published");
        List<Dtos.Section> sections = loadMenuSections(menu);
        return new Dtos.MenuDetail(
                menu.getMenuKey(), menu.getName(),
                new Dtos.RestaurantRef(r.getRestaurantKey(), r.getName()),
                sections);
    }

    public Dtos.DailyMenusResponse dailyMenus(LocalDate requestedDate) {
        return dailyMenus(requestedDate, todayBucharest());
    }

    Dtos.DailyMenusResponse dailyMenus(LocalDate requestedDate, LocalDate today) {
        Map<Long, Restaurant> activeRestaurants = new LinkedHashMap<>();
        for (Restaurant r : restaurants.findAll()) {
            if (r.getStatus() == RestaurantStatus.ACTIVE) {
                activeRestaurants.put(r.getId(), r);
            }
        }

        List<Menu> candidateMenus = menus.findAll().stream()
                .filter(m -> m.getStatus() == MenuStatus.PUBLISHED
                        && activeRestaurants.containsKey(m.getRestaurantId())
                        && isLunchMenu(m))
                .toList();

        java.util.List<LocalDate> availableDates = new java.util.ArrayList<>();
        for (int offset = 0; offset <= 6; offset++) {
            LocalDate d = today.plusDays(offset);
            boolean hasDatedMenu = candidateMenus.stream()
                    .anyMatch(m -> isDatedMenu(m) && isLunchMenuValidOn(m, d));
            if (hasDatedMenu) {
                availableDates.add(d);
            }
        }

        LocalDate req = (requestedDate != null) ? requestedDate : today;
        LocalDate effective = req;
        boolean nextWeekdayFallback = false;

        if (requestedDate == null) {
            boolean hasDatedToday = candidateMenus.stream()
                    .anyMatch(m -> isDatedMenu(m) && isLunchMenuValidOn(m, today));
            if (!hasDatedToday) {
                LocalDate nextAvailable = availableDates.stream()
                        .filter(d -> d.isAfter(today))
                        .findFirst()
                        .orElse(null);
                if (nextAvailable != null) {
                    effective = nextAvailable;
                    nextWeekdayFallback = true;
                }
            }
        }

        final LocalDate targetDate = effective;
        List<Menu> matchingMenus = candidateMenus.stream()
                .filter(m -> isLunchMenuValidOn(m, targetDate))
                .toList();

        if (matchingMenus.isEmpty()) {
            return new Dtos.DailyMenusResponse(
                    req, effective, nextWeekdayFallback, BUCHAREST_ZONE.getId(), availableDates, List.of());
        }

        java.util.Set<Long> matchedRestaurantIds = matchingMenus.stream()
                .map(Menu::getRestaurantId)
                .collect(java.util.stream.Collectors.toSet());
        Map<Long, String> previewThumbByRestaurant = batchRestaurantPreviewThumbnails(matchedRestaurantIds);

        List<Dtos.DailyMenuCard> cards = matchingMenus.stream()
                .sorted(Comparator
                        .comparingInt((Menu m) -> freshnessSortRank(effectiveFreshness(m)))
                        .thenComparing(m -> activeRestaurants.get(m.getRestaurantId()).getName(),
                                String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Menu::getName, String.CASE_INSENSITIVE_ORDER))
                .map(m -> {
                    Restaurant r = activeRestaurants.get(m.getRestaurantId());
                    List<Dtos.Section> sections = loadMenuSections(m);
                    BigDecimal minPrice = null;
                    BigDecimal maxPrice = null;
                    String currency = "RON";
                    for (Dtos.Section s : sections) {
                        for (Dtos.Item item : s.items()) {
                            if (!item.available() || item.price() == null)
                                continue;
                            if (item.currency() != null && !item.currency().isBlank()) {
                                currency = item.currency();
                            }
                            if (minPrice == null || item.price().compareTo(minPrice) < 0) {
                                minPrice = item.price();
                            }
                            if (maxPrice == null || item.price().compareTo(maxPrice) > 0) {
                                maxPrice = item.price();
                            }
                        }
                    }
                    String preview = previewThumbByRestaurant.get(r.getId());
                    if (preview == null) {
                        preview = firstSectionThumbnail(sections);
                    }
                    return new Dtos.DailyMenuCard(
                            m.getMenuKey(),
                            m.getName(),
                            m.getMenuType() == null ? MenuType.DAILY.name() : m.getMenuType().name(),
                            effectiveFreshness(m).name(),
                            m.getServingHours(),
                            m.getValidFrom(),
                            m.getValidTo(),
                            m.getUpdatedAt(),
                            m.getSourceUrl(),
                            new Dtos.DailyMenuRestaurant(
                                    r.getRestaurantKey(),
                                    r.getName(),
                                    r.getAddressLine(),
                                    r.getCity(),
                                    r.getLatitude(),
                                    r.getLongitude(),
                                    preview),
                            minPrice,
                            maxPrice,
                            currency,
                            sections);
                })
                .filter(card -> !card.sections().isEmpty())
                .toList();

        return new Dtos.DailyMenusResponse(
                req, effective, nextWeekdayFallback, BUCHAREST_ZONE.getId(), availableDates, cards);
    }

    private static final BigDecimal MIN_MAIN_COURSE_PRICE = new BigDecimal("20");
    private static final BigDecimal MIN_FALLBACK_FOOD_PRICE = new BigDecimal("18");
    private static final BigDecimal MIN_SALAD_MAIN_PRICE = new BigDecimal("24");
    private static final BigDecimal MAX_FEATURED_PRICE = new BigDecimal("95");

    private static final Pattern DRINK_SECTION_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:bautur\\w*|bar|bere|beer\\w*|draught|draft|vin|vinuri|vin\\s+la\\s+pahar|wine\\w*|"
                    + "cafea|coffee|ceai|tea|ciocolata\\s+calda|frappe\\w*|kombucha|infusions?|"
                    + "cocktail\\w*|mocktail\\w*|mixes|lassi|spritz|caipis|mojitos?|racoritoar\\w*|soft\\s+drinks?|"
                    + "sucuri|juices?|smoothies?|limonad\\w*|lemonade\\w*|fresh\\w*|energizant\\w*|"
                    + "apa|apa\\s+minerala|spirtoas\\w*|spirits?|alcool\\w*|whiske?y|vodka|gin|rom|rum|"
                    + "tequila|cognac|brandy|armagnac|vermouth|liqueur\\w*|lichior\\w*|bitter\\w*|cordial\\w*|"
                    + "distilat\\w*|digestiv\\w*|tuica|palinka|palinca|cidru|cider|shots?|tigari|cigarettes?|"
                    + "trabuc\\w*|bottle|hot\\s+drinks?|healthy\\s+drinks?|coolers?|driver.?s\\s+choice|"
                    + "non-alcoholic|scotch|bourbon|irish|single\\s+malt|champagne|prosecco|"
                    + "long\\s+drinks?|bauturi\\s+calde|aperitivo\\s+moments?)(?:\\b|$)");
    private static final Pattern DRINK_ITEM_NAME_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:palinc\\w*|palink\\w*|tuic\\w*|horinc\\w*|visinat\\w*|afinat\\w*|rachiu|"
                    + "jagermeister|red\\s+bull|prosecco|champagne|limonad\\w*|aperol\\s+spritz)(?:\\b|$)");
    private static final Pattern ALCOHOL_VOLUME_PATTERN = Pattern.compile(
            "(?:\\bvol\\.?\\s*alc\\.?|\\balc\\.?\\s*\\d+\\s*%)");
    private static final Pattern SIDE_OR_EXTRA_SECTION_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:desert\\w*|dessert\\w*|sweets?|dulci\\w*|prajitur\\w*|tort\\w*|"
                    + "garnitur\\w*|sides?|sos|sosuri|sauces?|extra\\w*|diverse|paine|bread|naan|chapati|roti|"
                    + "toppings?|muraturi|kids\\s*menu|meniu\\s*copii|pasta\\s+kit|"
                    + "platouri\\s+evenimente|sharing\\s+platters?|platouri\\s+pentru\\s+impartit|"
                    + "platter\\w*|platouri|box\\s+combo|salate\\s+de\\s+insotire|de\\s+savurat\\s+langa|"
                    + "daca\\s+doriti\\s+extra|focaccia\\s*/\\s*paine|podoabe)(?:\\b|$)|^(?:orez|rice)$");
    private static final Pattern SOUP_OR_STARTER_SECTION_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:supe?|ciorb\\w*|soups?|antreu\\w*|aperitiv\\w*|starter\\w*|appetizer\\w*|gustar\\w*|nigiri|sashimi)(?:\\b|$)");
    private static final Pattern SALAD_SECTION_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:salat\\w*)(?:\\b|$)");
    private static final Pattern MAIN_SOUP_ITEM_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:ramen|pho|tom\\s+kha|tom\\s+yum|laksa|udon|tsukemen)(?:\\b|$)");
    private static final Pattern SIDE_OR_ADDON_ITEM_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:smantana|ardei\\s+iute|paine|chifla|crutoane|ketchup|maioneza|mustar|mujdei|"
                    + "parmezan|focaccia|schiaccia\\w*|piadina|lipie|naan|pappadum|papadum|mamaliga|"
                    + "cartof[it]\\s+(?:prajiti|dulci|piure)|cheese\\s+fries|"
                    + "orez\\s+simplu|orez\\s+fiert|orez\\s+cu\\s+susan|orez\\s+basmati|salad\\s+mix|green\\s+beans|"
                    + "broccoli\\s+with\\s+butter|salata\\s+de\\s+(?:varza|castraveti|rosii|sfecla)|"
                    + "muraturi|gogosari|castraveti\\s+murati|sos\\s+de\\s+|extra\\s+|topping\\s+|"
                    + "unt\\s+cu\\s+|paine\\s+prajita|bruschete\\s+simple|cheesecake|tiramisu|lava\\s+cake|papanasi|gomboti)(?:\\b|$)");
    private static final Pattern PER_100G_PATTERN = Pattern.compile(
            "(?:/\\s*100\\s*g|\\bper\\s+100\\s*g|\\bpret\\s*/\\s*100\\s*g|\\b100\\s*g\\s*/\\s*\\d|\\bmin\\.?\\s*[3-9]\\d{2}\\s*g\\b)");
    private static final Pattern GENERIC_SECTION_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:meniu|menu|meniuri|kitchen|preparate|fel\\s*principal|feluri\\s*principale|"
                    + "main\\s*course|portii|pranz\\s*si\\s*cina|special\\s*dishes|meniu\\s*mancare|"
                    + "meniu\\s*a\\s*la\\s*carte|meniu\\s*permanent|diverse|specialitatea\\s*casei)(?:\\b|$)");
    private static final Pattern PERMANENT_VEGAN_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:vegan\\w*|de\\s+post|plant\\s*based)(?:\\b|$)");
    private static final Pattern PERMANENT_VEG_PATTERN = Pattern.compile(
            "(?:^|\\b)(?:vegetarian\\w*|veggie|fara\\s+carne)(?:\\b|$)");

    /**
     * Batch-loads permanent à la carte food offers across all active restaurants
     * (zero N+1).
     * Excludes drinks/bar menus and computes realistic main-course starting prices,
     * dietary flags,
     * cuisine highlights, and 4 diverse featured dishes per venue. Ordering is 100%
     * deterministic
     * so downstream group-poll option fingerprints remain stable across requests.
     */
    public List<Dtos.PermanentVenueOffer> permanentVenueOffers() {
        if (restaurants == null || menus == null || menuItems == null || products == null) {
            return List.of();
        }
        LocalDate today = todayBucharest();
        List<Restaurant> activeList = restaurants.findAll().stream()
                .filter(r -> r.getStatus() == RestaurantStatus.ACTIVE)
                .sorted(Comparator.comparing(Restaurant::getName, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Restaurant::getRestaurantKey))
                .toList();
        if (activeList.isEmpty())
            return List.of();

        Map<Long, Restaurant> activeById = new LinkedHashMap<>();
        for (Restaurant r : activeList)
            activeById.put(r.getId(), r);

        List<Menu> allPermanentMenus = menus.findAll().stream()
                .filter(m -> m.getStatus() == MenuStatus.PUBLISHED
                        && activeById.containsKey(m.getRestaurantId())
                        && (m.getMenuType() == null || m.getMenuType() == MenuType.PERMANENT)
                        && !isLunchMenu(m)
                        && !isMenuExpiredOn(m, today))
                .sorted(Comparator.comparing(Menu::getRestaurantId)
                        .thenComparing(Menu::getMenuKey))
                .toList();
        if (allPermanentMenus.isEmpty())
            return List.of();

        Map<Long, Menu> permMenuById = new LinkedHashMap<>();
        Map<Long, Menu> foodMenuById = new LinkedHashMap<>();
        for (Menu m : allPermanentMenus) {
            permMenuById.put(m.getId(), m);
            if (!isDrinkSection(m.getName())) {
                foodMenuById.put(m.getId(), m);
            }
        }
        if (foodMenuById.isEmpty())
            return List.of();

        Map<Long, Product> activeProductById = new HashMap<>();
        for (Product p : products.findAll()) {
            if (p.getStatus() == ProductStatus.ACTIVE && activeById.containsKey(p.getRestaurantId())) {
                activeProductById.put(p.getId(), p);
            }
        }
        Map<Long, List<ProductIngredient>> ingredientsByProduct = (ingredients == null)
                ? Map.of()
                : loadAllIngredientsByProduct();

        Map<Long, Set<Long>> allPermProductIdsByVenue = new HashMap<>();
        Map<Long, List<PermanentRawEntry>> foodEntriesByVenue = new HashMap<>();
        List<MenuItem> allMenuItems = menuItems.findAll().stream()
                .sorted(Comparator.comparing(MenuItem::getMenuId)
                        .thenComparingInt(MenuItem::getSortOrder)
                        .thenComparing(MenuItem::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();

        for (MenuItem mi : allMenuItems) {
            Menu anyPerm = permMenuById.get(mi.getMenuId());
            if (anyPerm == null)
                continue;
            Product p = activeProductById.get(mi.getProductId());
            if (p == null)
                continue;
            allPermProductIdsByVenue
                    .computeIfAbsent(anyPerm.getRestaurantId(), ignored -> new HashSet<>())
                    .add(p.getId());

            Menu foodMenu = foodMenuById.get(mi.getMenuId());
            if (foodMenu == null || !mi.isAvailable())
                continue;
            String rawSection = (mi.getSectionName() == null) ? "" : mi.getSectionName().trim();
            if (isDrinkSection(rawSection) || isDrinkSection(p.getCategory()))
                continue;
            String displaySection = pickDisplaySection(foodMenu.getName(), rawSection,
                    activeById.get(foodMenu.getRestaurantId()).getName());
            if (isDrinkSection(displaySection))
                continue;
            if (DRINK_ITEM_NAME_PATTERN.matcher(normalizeSearchText(p.getName())).find()
                    || ALCOHOL_VOLUME_PATTERN.matcher(normalizeSearchText(p.getDescription())).find()) {
                continue;
            }

            foodEntriesByVenue
                    .computeIfAbsent(foodMenu.getRestaurantId(), ignored -> new ArrayList<>())
                    .add(new PermanentRawEntry(foodMenu, mi, p, displaySection));
        }

        if (foodEntriesByVenue.isEmpty())
            return List.of();
        Map<Long, String> previewThumbByRestaurant = (photos == null)
                ? Map.of()
                : batchRestaurantPreviewThumbnails(foodEntriesByVenue.keySet());

        List<Dtos.PermanentVenueOffer> offers = new ArrayList<>();
        for (Restaurant r : activeList) {
            List<PermanentRawEntry> rawEntries = foodEntriesByVenue.get(r.getId());
            if (rawEntries == null || rawEntries.isEmpty())
                continue;

            // Deduplicate by productId (keep first/lowest priced appearance).
            Map<Long, PermanentRawEntry> uniqueByProduct = new LinkedHashMap<>();
            for (PermanentRawEntry e : rawEntries) {
                PermanentRawEntry existing = uniqueByProduct.get(e.product().getId());
                if (existing == null || (e.item().getPrice() != null
                        && (existing.item().getPrice() == null
                                || e.item().getPrice().compareTo(existing.item().getPrice()) < 0))) {
                    uniqueByProduct.put(e.product().getId(), e);
                }
            }

            List<Dtos.PermanentDish> foodDishes = new ArrayList<>();
            BigDecimal minMainPrice = null;
            BigDecimal minFallbackFoodPrice = null;
            String currency = "RON";
            boolean hasVeg = false;
            boolean hasVegan = false;
            Set<String> highlightSections = new LinkedHashSet<>();

            for (PermanentRawEntry e : uniqueByProduct.values()) {
                Product p = e.product();
                MenuItem mi = e.item();
                String section = e.displaySection();
                String normSection = normalizeSearchText(section);
                String normMenu = normalizeSearchText(e.menu().getName());
                String normName = normalizeSearchText(p.getName());

                boolean sideOrExtra = SIDE_OR_EXTRA_SECTION_PATTERN.matcher(normSection).find()
                        || SIDE_OR_EXTRA_SECTION_PATTERN.matcher(normMenu).find()
                        || SIDE_OR_ADDON_ITEM_PATTERN.matcher(normName).find();
                if (sideOrExtra)
                    continue;

                BigDecimal price = mi.getPrice();
                String itemCurr = (mi.getCurrency() == null || mi.getCurrency().isBlank()) ? "RON"
                        : mi.getCurrency().trim();
                boolean isSoupOrStarter = SOUP_OR_STARTER_SECTION_PATTERN.matcher(normSection).find()
                        || SOUP_OR_STARTER_SECTION_PATTERN.matcher(normMenu).find();
                boolean isMainSoup = MAIN_SOUP_ITEM_PATTERN.matcher(normName).find()
                        || MAIN_SOUP_ITEM_PATTERN.matcher(normSection).find();
                boolean isSalad = SALAD_SECTION_PATTERN.matcher(normSection).find()
                        || SALAD_SECTION_PATTERN.matcher(normMenu).find();
                boolean per100g = PER_100G_PATTERN.matcher(
                        normalizeSearchText(p.getName() + " " + Objects.toString(p.getDescription(), "")
                                + " " + Objects.toString(p.getWeightText(), "")))
                        .find();

                boolean mainCourse = false;
                if (price != null && !per100g) {
                    if (isMainSoup && price.compareTo(MIN_MAIN_COURSE_PRICE) >= 0) {
                        mainCourse = true;
                    } else if (isSalad && price.compareTo(MIN_SALAD_MAIN_PRICE) >= 0) {
                        mainCourse = true;
                    } else if (!isSoupOrStarter && !isSalad && price.compareTo(MIN_MAIN_COURSE_PRICE) >= 0) {
                        mainCourse = true;
                    }
                }

                List<ProductIngredient> ingRows = ingredientsByProduct.getOrDefault(p.getId(), List.of());
                DietaryClassifier.Dtos_Dietary classified = DietaryClassifier.classify(ingRows, splitTags(p.getTags()));
                String dietText = normalizeSearchText(
                        section + " " + p.getName() + " " + Objects.toString(p.getTags(), ""));
                boolean vegan = !Boolean.FALSE.equals(classified.vegan())
                        && (Boolean.TRUE.equals(classified.vegan())
                                || PERMANENT_VEGAN_PATTERN.matcher(dietText).find());
                boolean vegetarian = !Boolean.FALSE.equals(classified.vegetarian())
                        && (vegan || Boolean.TRUE.equals(classified.vegetarian())
                                || PERMANENT_VEG_PATTERN.matcher(dietText).find());

                Dtos.PermanentDish dish = new Dtos.PermanentDish(
                        p.getProductKey(),
                        p.getName(),
                        section,
                        p.getDescription(),
                        price,
                        itemCurr,
                        p.getTags(),
                        vegetarian,
                        vegan,
                        mainCourse);
                foodDishes.add(dish);

                if (mainCourse) {
                    if (minMainPrice == null || price.compareTo(minMainPrice) < 0) {
                        minMainPrice = price;
                        currency = itemCurr;
                    }
                    String niceLabel = cleanHighlightLabel(section, r.getName());
                    if (niceLabel != null)
                        highlightSections.add(niceLabel);
                }
                if (price != null && price.compareTo(MIN_FALLBACK_FOOD_PRICE) >= 0) {
                    if (minFallbackFoodPrice == null || price.compareTo(minFallbackFoodPrice) < 0) {
                        minFallbackFoodPrice = price;
                    }
                }
                boolean substantialForDiet = mainCourse
                        || (price != null && price.compareTo(MIN_FALLBACK_FOOD_PRICE) >= 0);
                if (substantialForDiet && vegetarian)
                    hasVeg = true;
                if (substantialForDiet && vegan)
                    hasVegan = true;
            }

            if (foodDishes.isEmpty())
                continue;

            // Deterministic ordering: mains first, then section priority, then sensible
            // price, then name.
            foodDishes.sort(Comparator
                    .comparingInt((Dtos.PermanentDish d) -> d.mainCourse() ? 0 : 1)
                    .thenComparingInt(d -> permanentSectionPriority(d.sectionName()))
                    .thenComparing(d -> d.price() == null ? new BigDecimal("9999") : d.price())
                    .thenComparing(Dtos.PermanentDish::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Dtos.PermanentDish::productKey));

            BigDecimal effectiveMinPrice = (minMainPrice != null) ? minMainPrice : minFallbackFoodPrice;
            if (effectiveMinPrice == null) {
                effectiveMinPrice = foodDishes.stream()
                        .map(Dtos.PermanentDish::price)
                        .filter(Objects::nonNull)
                        .min(BigDecimal::compareTo)
                        .orElse(null);
            }

            List<Dtos.PermanentDish> featured = pickFeaturedPermanentDishes(foodDishes);
            List<String> highlights = highlightSections.stream()
                    .sorted(Comparator.comparingInt(PublicApiService::permanentSectionPriority)
                            .thenComparing(String::compareToIgnoreCase))
                    .limit(3)
                    .toList();
            int totalProductCount = allPermProductIdsByVenue.getOrDefault(r.getId(), Set.of()).size();

            offers.add(new Dtos.PermanentVenueOffer(
                    new Dtos.DailyMenuRestaurant(
                            r.getRestaurantKey(),
                            r.getName(),
                            r.getAddressLine(),
                            r.getCity(),
                            r.getLatitude(),
                            r.getLongitude(),
                            previewThumbByRestaurant.get(r.getId())),
                    "alacarte-" + r.getRestaurantKey(),
                    foodDishes.size(),
                    Math.max(totalProductCount, foodDishes.size()),
                    effectiveMinPrice,
                    currency,
                    hasVeg,
                    hasVegan,
                    highlights,
                    featured,
                    foodDishes));
        }

        return offers;
    }

    private record PermanentRawEntry(Menu menu, MenuItem item, Product product, String displaySection) {
    }

    static boolean isDrinkSection(String name) {
        if (name == null || name.isBlank())
            return false;
        return DRINK_SECTION_PATTERN.matcher(normalizeSearchText(name)).find();
    }

    private static String pickDisplaySection(String menuName, String sectionName, String venueName) {
        String s = (sectionName == null) ? "" : sectionName.trim();
        String m = (menuName == null) ? "" : menuName.trim();
        String normS = normalizeSearchText(s);
        String normV = normalizeSearchText(venueName);
        if (s.isEmpty() || normS.equals("meniu") || normS.equals("menu") || normS.equals(normV)) {
            return m.isEmpty() ? "Meniu" : m;
        }
        return s;
    }

    private static String cleanHighlightLabel(String section, String venueName) {
        if (section == null || section.isBlank())
            return null;
        String trimmed = section.trim();
        // Strip bilingual English tail after " - " or "-" when Romanian comes first
        // (e.g. "Pește- Fish")
        int dashIdx = trimmed.indexOf('-');
        if (dashIdx >= 4 && trimmed.length() > dashIdx + 3) {
            String left = trimmed.substring(0, dashIdx).trim();
            if (!left.isEmpty() && !left.equalsIgnoreCase("Non")) {
                trimmed = left;
            }
        }
        String norm = normalizeSearchText(trimmed);
        if (norm.length() < 3 || norm.length() > 28)
            return null;
        if (GENERIC_SECTION_PATTERN.matcher(norm).find())
            return null;
        if (norm.equals(normalizeSearchText(venueName)))
            return null;
        return trimmed;
    }

    private static int permanentSectionPriority(String section) {
        String s = normalizeSearchText(section);
        if (s.contains("pizza"))
            return 1;
        if (s.contains("burger") || s.contains("noborger"))
            return 2;
        if (s.contains("paste") || s.contains("pasta") || s.contains("noodles") || s.contains("wok"))
            return 3;
        if (s.contains("curry") || s.contains("ramen") || s.contains("sushi"))
            return 4;
        if (s.contains("brunch") || s.contains("mic dejun") || s.contains("breakfast"))
            return 5;
        if (s.contains("fel") || s.contains("main") || s.contains("grill") || s.contains("gratar")
                || s.contains("traditional") || s.contains("pranz"))
            return 6;
        if (s.contains("pui") || s.contains("pasare") || s.contains("porc") || s.contains("vita")
                || s.contains("peste"))
            return 7;
        if (s.contains("plant") || s.contains("veggie") || s.contains("vegetarian"))
            return 8;
        if (s.contains("salat"))
            return 9;
        if (s.contains("supe") || s.contains("ciorb") || s.contains("soup"))
            return 10;
        return 12;
    }

    private static List<Dtos.PermanentDish> pickFeaturedPermanentDishes(List<Dtos.PermanentDish> sortedDishes) {
        List<Dtos.PermanentDish> pool = sortedDishes.stream()
                .filter(d -> d.price() != null && d.price().compareTo(MAX_FEATURED_PRICE) <= 0)
                .toList();
        if (pool.isEmpty())
            pool = sortedDishes;

        List<Dtos.PermanentDish> picked = new ArrayList<>(4);
        Set<String> usedKeys = new HashSet<>();
        Set<String> usedSections = new HashSet<>();

        // Pass 1: 1 main course per distinct section (up to 3) so the preview feels
        // varied.
        for (Dtos.PermanentDish d : pool) {
            if (picked.size() >= 3)
                break;
            if (!d.mainCourse())
                continue;
            String secKey = normalizeSearchText(d.sectionName());
            if (usedSections.add(secKey) && usedKeys.add(d.productKey())) {
                picked.add(d);
            }
        }
        // Pass 2: include a vegetarian main/dish in slot 4 if available and not already
        // represented.
        if (picked.size() < 4 && picked.stream().noneMatch(Dtos.PermanentDish::vegetarian)) {
            pool.stream()
                    .filter(d -> d.vegetarian() && !usedKeys.contains(d.productKey()))
                    .findFirst()
                    .ifPresent(d -> {
                        usedKeys.add(d.productKey());
                        picked.add(d);
                    });
        }
        // Pass 3: top up to 4 from remaining main courses (distinct sections first,
        // then any food).
        for (Dtos.PermanentDish d : pool) {
            if (picked.size() >= 4)
                break;
            if (!usedKeys.contains(d.productKey()) && usedSections.add(normalizeSearchText(d.sectionName()))) {
                usedKeys.add(d.productKey());
                picked.add(d);
            }
        }
        for (Dtos.PermanentDish d : pool) {
            if (picked.size() >= 4)
                break;
            if (usedKeys.add(d.productKey())) {
                picked.add(d);
            }
        }
        return picked;
    }

    private List<Dtos.Section> loadMenuSections(Menu menu) {
        List<MenuItem> items = menuItems.findByMenuIdOrderBySortOrderAsc(menu.getId());
        Map<String, java.util.List<Dtos.Item>> grouped = new LinkedHashMap<>();
        for (MenuItem mi : items) {
            Product p = products.findById(mi.getProductId()).orElse(null);
            if (p == null || p.getStatus() != ProductStatus.ACTIVE)
                continue;
            List<Photo> orderedPhotos = orderedActiveProductPhotos(p.getRestaurantId(), p.getId());
            Photo primary = orderedPhotos.isEmpty() ? null : orderedPhotos.get(0);
            Dtos.ImageRef img = (primary == null) ? null
                    : new Dtos.ImageRef(
                            photoContentUrl(primary.getPhotoKey()),
                            thumbnailUrl(primary.getPhotoKey()),
                            primary.getSourceType() == null ? null : primary.getSourceType().name());
            List<Dtos.Photo> itemPhotos = orderedPhotos.stream()
                    .map(PublicApiService::toPhotoDto)
                    .toList();
            ProductEnrichment enrich = loadEnrichment(p);
            Dtos.Item item = new Dtos.Item(
                    p.getProductKey(), p.getName(), p.getDescription(),
                    mi.getPrice(), mi.getCurrency(), p.getWeightText(),
                    p.getWeightGrams(), p.getCategory(), p.getTags(),
                    mi.getSpiceLevel(),
                    mi.isAvailable(), img, itemPhotos,
                    enrich.nutrition(), enrich.ingredients(), enrich.dietary());
            grouped.computeIfAbsent(mi.getSectionName(), k -> new java.util.ArrayList<>()).add(item);
        }
        return grouped.entrySet().stream()
                .map(e -> new Dtos.Section(e.getKey(), e.getValue()))
                .toList();
    }

    private Map<Long, String> batchRestaurantPreviewThumbnails(java.util.Set<Long> restaurantIds) {
        java.util.Map<Long, String> previewThumbByRestaurant = new java.util.HashMap<>();
        java.util.Map<Long, Integer> previewRankByRestaurant = new java.util.HashMap<>();
        for (Photo ph : photos.findAll()) {
            if (ph.getStatus() != PhotoStatus.ACTIVE || !restaurantIds.contains(ph.getRestaurantId()))
                continue;
            int rank = (ph.getProductId() == null && ph.isPrimaryPhoto()) ? 0
                    : (ph.getProductId() == null) ? 1
                            : (ph.isPrimaryPhoto() && ph.getSourceType() != PhotoSourceType.USER_CONTRIBUTED) ? 2
                                    : (ph.getSourceType() != PhotoSourceType.USER_CONTRIBUTED) ? 3 : 4;
            Integer existingRank = previewRankByRestaurant.get(ph.getRestaurantId());
            if (existingRank == null || rank < existingRank) {
                previewRankByRestaurant.put(ph.getRestaurantId(), rank);
                previewThumbByRestaurant.put(ph.getRestaurantId(), thumbnailUrl(ph.getPhotoKey()));
            }
        }
        return previewThumbByRestaurant;
    }

    private static String firstSectionThumbnail(List<Dtos.Section> sections) {
        for (Dtos.Section section : sections) {
            for (Dtos.Item item : section.items()) {
                if (item.image() != null && item.image().thumbnailUrl() != null) {
                    return item.image().thumbnailUrl();
                }
            }
        }
        return null;
    }

    private static MenuFreshness effectiveFreshness(Menu menu) {
        if (menu.getFreshness() != null)
            return menu.getFreshness();
        if (menu.getMenuType() == MenuType.WEEKLY)
            return MenuFreshness.WEEKLY_SCHEDULE;
        if (menu.getMenuType() == MenuType.DAILY)
            return MenuFreshness.VERIFIED_TODAY;
        return MenuFreshness.FIXED_LUNCH;
    }

    private static int freshnessSortRank(MenuFreshness freshness) {
        return switch (freshness) {
            case VERIFIED_TODAY -> 0;
            case WEEKLY_SCHEDULE -> 1;
            case FIXED_LUNCH -> 2;
        };
    }

    private List<Menu> visibleRestaurantMenus(Long restaurantId, LocalDate today) {
        List<Menu> published = menus.findByRestaurantIdAndStatus(restaurantId, MenuStatus.PUBLISHED).stream()
                .filter(m -> !isMenuExpiredOn(m, today))
                .toList();
        List<Menu> validToday = published.stream()
                .filter(m -> isMenuValidToday(m, today))
                .toList();
        if (!validToday.isEmpty()) {
            return validToday;
        }
        // If a lunch-only restaurant only has upcoming dated menus (e.g. Monday's menu
        // viewed on Sunday evening), expose the earliest upcoming date instead of
        // blank.
        LocalDate earliestUpcoming = published.stream()
                .map(Menu::getValidFrom)
                .filter(d -> d != null && d.isAfter(today))
                .min(LocalDate::compareTo)
                .orElse(null);
        if (earliestUpcoming == null) {
            return List.of();
        }
        return published.stream()
                .filter(m -> isMenuValidOn(m, earliestUpcoming))
                .toList();
    }

    public List<Dtos.ProductSummary> listProducts(String q, String restaurantKey, String menuKey,
            String section, BigDecimal minPrice, BigDecimal maxPrice,
            Boolean hasPhoto, Boolean available,
            int page, int size) {
        return listProducts(q, restaurantKey, menuKey, section, minPrice, maxPrice,
                hasPhoto, available, false, null, page, size);
    }

    public List<Dtos.ProductSummary> listProducts(String q, String restaurantKey, String menuKey,
            String section, BigDecimal minPrice, BigDecimal maxPrice,
            Boolean hasPhoto, Boolean available,
            boolean includeDetails, String sort,
            int page, int size) {
        int safePage = Math.max(0, page);
        int maxAllowedSize = includeDetails || "diverse".equalsIgnoreCase(sort) ? 250 : 100;
        int safeSize = Math.min(Math.max(1, size), maxAllowedSize);
        List<String> tokens = searchTokens(q);
        // Preload ingredients in a single query when searching or returning details
        // so we never issue N+1 ingredient queries.
        java.util.Map<Long, List<ProductIngredient>> ingredientRowsByProduct = (!tokens.isEmpty() || includeDetails)
                ? loadAllIngredientsByProduct()
                : java.util.Map.of();
        java.util.Map<Long, String> ingredientsByProduct = tokens.isEmpty()
                ? java.util.Map.of()
                : buildIngredientSearchIndex(ingredientRowsByProduct);
        // For the simple filters we can push them down to the repository
        // (restaurant scope and text match). The rest (menu/section/price/
        // availability/has-photo) are evaluated in-memory because the cross-
        // table filtering would otherwise require either Specifications or
        // many narrow query methods, neither of which is worth the cost for
        // a public read endpoint with this volume.
        Iterable<Product> source = (restaurantKey != null && !restaurantKey.isBlank())
                ? products.findByRestaurantId(restaurantIdFor(restaurantKey).orElse(-1L))
                : products.findAll();
        java.util.List<Product> filtered = new java.util.ArrayList<>();
        for (Product p : source) {
            if (!publicProduct(p))
                continue;
            if (!tokens.isEmpty() && !productMatchesQuery(p, tokens, ingredientsByProduct)) {
                continue;
            }
            if (menuKey != null && !menuKey.isBlank()
                    && !productIdsInMenu(menuKey).contains(p.getId())) {
                continue;
            }
            if (section != null && !section.isBlank()
                    && !productMatchesSection(p.getId(), section)) {
                continue;
            }
            if ((minPrice != null || maxPrice != null)
                    && !productPriceInRange(p.getId(), minPrice, maxPrice)) {
                continue;
            }
            if (Boolean.TRUE.equals(available) && !productAvailable(p.getId())) {
                continue;
            }
            if (Boolean.TRUE.equals(hasPhoto)
                    && photos.findByRestaurantIdAndProductIdAndStatus(
                            p.getRestaurantId(), p.getId(), PhotoStatus.ACTIVE).isEmpty()) {
                continue;
            }
            filtered.add(p);
        }
        java.util.List<Product> ordered;
        if ("diverse".equalsIgnoreCase(sort)) {
            ordered = interleaveByRestaurant(filtered, tokens);
        } else {
            Comparator<Product> order = tokens.isEmpty()
                    ? Comparator.comparing(Product::getName, String.CASE_INSENSITIVE_ORDER)
                    : Comparator.comparingInt((Product p) -> productMatchesName(p, tokens) ? 0 : 1)
                            .thenComparing(Product::getName, String.CASE_INSENSITIVE_ORDER);
            ordered = filtered.stream().sorted(order).toList();
        }
        return ordered.stream()
                .skip((long) safePage * safeSize)
                .limit(safeSize)
                .map(p -> toProductSummary(p,
                        includeDetails ? ingredientRowsByProduct.getOrDefault(p.getId(), List.of()) : List.of()))
                .toList();
    }

    private java.util.List<Product> interleaveByRestaurant(java.util.List<Product> list, List<String> tokens) {
        java.util.Map<Long, java.util.Deque<Product>> buckets = new java.util.LinkedHashMap<>();
        Comparator<Product> withinBucket = Comparator
                .comparingInt((Product p) -> (!tokens.isEmpty() && productMatchesName(p, tokens)) ? 0 : 1)
                .thenComparingInt((Product p) -> (p.getDescription() != null && !p.getDescription().isBlank()) ? 0 : 1)
                .thenComparingInt((Product p) -> Math.abs(p.getProductKey().hashCode()));
        java.util.List<Product> sorted = list.stream()
                .sorted(Comparator.comparing(Product::getRestaurantId).thenComparing(withinBucket))
                .toList();
        for (Product p : sorted) {
            buckets.computeIfAbsent(p.getRestaurantId(), k -> new java.util.ArrayDeque<>()).add(p);
        }
        java.util.List<Product> result = new java.util.ArrayList<>(list.size());
        boolean progress = true;
        while (progress) {
            progress = false;
            for (java.util.Deque<Product> q : buckets.values()) {
                if (!q.isEmpty()) {
                    result.add(q.pollFirst());
                    progress = true;
                }
            }
        }
        return result;
    }

    private java.util.Map<Long, List<ProductIngredient>> loadAllIngredientsByProduct() {
        java.util.Map<Long, List<ProductIngredient>> grouped = new java.util.HashMap<>();
        for (ProductIngredient pi : ingredients.findAll()) {
            if (pi.getId() == null || pi.getName() == null || pi.getName().isBlank())
                continue;
            grouped.computeIfAbsent(pi.getId().getProductId(), k -> new java.util.ArrayList<>()).add(pi);
        }
        grouped.values().forEach(rows -> rows.sort(Comparator.comparingInt(pi -> pi.getId().getPosition())));
        return grouped;
    }

    private static java.util.Map<Long, String> buildIngredientSearchIndex(
            java.util.Map<Long, List<ProductIngredient>> rowsByProduct) {
        java.util.Map<Long, String> result = new java.util.HashMap<>(rowsByProduct.size());
        rowsByProduct.forEach((id, rows) -> {
            StringBuilder sb = new StringBuilder();
            for (ProductIngredient pi : rows) {
                sb.append(' ').append(pi.getName());
            }
            result.put(id, normalizeSearchText(sb.toString()));
        });
        return result;
    }

    private static boolean productMatchesName(Product p, List<String> tokens) {
        String name = normalizeSearchText(p.getName());
        for (String tok : tokens) {
            if (!name.contains(tok))
                return false;
        }
        return true;
    }

    private static boolean productMatchesQuery(Product p, List<String> tokens,
            java.util.Map<Long, String> ingredientsByProduct) {
        StringBuilder haystack = new StringBuilder();
        appendNormalized(haystack, p.getName());
        appendNormalized(haystack, p.getProductKey());
        appendNormalized(haystack, p.getDescription());
        appendNormalized(haystack, p.getCategory());
        appendNormalized(haystack, p.getTags());
        String ings = ingredientsByProduct.get(p.getId());
        if (ings != null && !ings.isEmpty()) {
            haystack.append(' ').append(ings);
        }
        String text = haystack.toString();
        for (String tok : tokens) {
            if (!text.contains(tok))
                return false;
        }
        return true;
    }

    private static void appendNormalized(StringBuilder target, String raw) {
        if (raw == null || raw.isBlank())
            return;
        if (!target.isEmpty())
            target.append(' ');
        target.append(normalizeSearchText(raw));
    }

    private static List<String> searchTokens(String q) {
        String norm = normalizeSearchText(q);
        if (norm.isEmpty())
            return List.of();
        return java.util.Arrays.stream(norm.split("\\s+"))
                .filter(s -> !s.isEmpty())
                .toList();
    }

    static String normalizeSearchText(String raw) {
        if (raw == null || raw.isBlank())
            return "";
        String decomposed = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKD);
        StringBuilder out = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) {
                out.append(Character.toLowerCase(c));
            }
        }
        return out.toString().trim();
    }

    public static LocalDate todayBucharest() {
        return LocalDate.now(BUCHAREST_ZONE);
    }

    public static boolean isMenuExpiredOn(Menu menu, LocalDate date) {
        return menu.getValidTo() != null && date.isAfter(menu.getValidTo());
    }

    public static boolean isMenuValidOn(Menu menu, LocalDate date) {
        if (menu.getValidFrom() != null && date.isBefore(menu.getValidFrom())) {
            return false;
        }
        if (menu.getValidTo() != null && date.isAfter(menu.getValidTo())) {
            return false;
        }
        return true;
    }

    private static boolean isDatedMenu(Menu menu) {
        return menu.getValidFrom() != null || menu.getValidTo() != null;
    }

    private static boolean isLunchMenu(Menu menu) {
        return menu.getMenuType() == MenuType.DAILY
                || menu.getMenuType() == MenuType.WEEKLY
                || menu.getFreshness() != null;
    }

    private static boolean isLunchMenuValidOn(Menu menu, LocalDate date) {
        if (!isLunchMenu(menu))
            return false;
        if (menu.getMenuType() == MenuType.DAILY
                && !isDatedMenu(menu)
                && menu.getFreshness() != MenuFreshness.FIXED_LUNCH) {
            return false;
        }
        return isMenuValidOn(menu, date);
    }

    private static boolean isMenuValidToday(Menu menu, LocalDate today) {
        if (isMenuExpiredOn(menu, today))
            return false;
        if (menu.getMenuType() == MenuType.DAILY
                && !isDatedMenu(menu)
                && menu.getFreshness() != MenuFreshness.FIXED_LUNCH) {
            return false;
        }
        return isMenuValidOn(menu, today);
    }

    private boolean nonExpiredPublishedMenu(Menu menu) {
        return menu.getStatus() == MenuStatus.PUBLISHED
                && !isMenuExpiredOn(menu, todayBucharest())
                && restaurants.findById(menu.getRestaurantId())
                        .map(r -> r.getStatus() == RestaurantStatus.ACTIVE).orElse(false);
    }

    private boolean publicMenu(Menu menu) {
        return menu.getStatus() == MenuStatus.PUBLISHED
                && isMenuValidToday(menu, todayBucharest())
                && restaurants.findById(menu.getRestaurantId())
                        .map(r -> r.getStatus() == RestaurantStatus.ACTIVE).orElse(false);
    }

    private List<MenuItem> nonExpiredPublicItems(Long productId) {
        return menuItems.findByProductId(productId).stream()
                .filter(mi -> menus.findById(mi.getMenuId()).map(this::nonExpiredPublishedMenu).orElse(false))
                .toList();
    }

    private List<MenuItem> publicItems(Long productId) {
        return menuItems.findByProductId(productId).stream()
                .filter(mi -> menus.findById(mi.getMenuId()).map(this::publicMenu).orElse(false)).toList();
    }

    private boolean nonExpiredPublicProduct(Product product) {
        return product.getStatus() == ProductStatus.ACTIVE
                && restaurants.findById(product.getRestaurantId())
                        .map(r -> r.getStatus() == RestaurantStatus.ACTIVE).orElse(false)
                && !nonExpiredPublicItems(product.getId()).isEmpty();
    }

    private boolean publicProduct(Product product) {
        return product.getStatus() == ProductStatus.ACTIVE
                && restaurants.findById(product.getRestaurantId())
                        .map(r -> r.getStatus() == RestaurantStatus.ACTIVE).orElse(false)
                && !publicItems(product.getId()).isEmpty();
    }

    private java.util.Optional<Long> restaurantIdFor(String key) {
        return restaurants.findByRestaurantKey(key).map(Restaurant::getId);
    }

    private List<Long> productIdsInMenu(String menuKey) {
        return menus.findByMenuKey(menuKey)
                .filter(this::publicMenu)
                .map(m -> menuItems.findByMenuIdOrderBySortOrderAsc(m.getId()).stream()
                        .map(MenuItem::getProductId).toList())
                .orElse(List.of());
    }

    private boolean productMatchesSection(Long productId, String section) {
        return publicItems(productId).stream()
                .anyMatch(mi -> section.equals(mi.getSectionName()));
    }

    private boolean productPriceInRange(Long productId, BigDecimal min, BigDecimal max) {
        return publicItems(productId).stream()
                .anyMatch(mi -> (min == null || (mi.getPrice() != null && mi.getPrice().compareTo(min) >= 0))
                        && (max == null || (mi.getPrice() != null && mi.getPrice().compareTo(max) <= 0)));
    }

    private boolean productAvailable(Long productId) {
        return publicItems(productId).stream().anyMatch(MenuItem::isAvailable);
    }

    public Dtos.ProductDetail productDetail(String productKey) {
        Product p = products.findByProductKey(productKey)
                .filter(this::nonExpiredPublicProduct)
                .orElseThrow(() -> new NoSuchElementException("Product not found: " + productKey));
        Restaurant r = restaurants.findById(p.getRestaurantId())
                .orElseThrow(() -> new NoSuchElementException("Restaurant gone: " + p.getRestaurantId()));
        List<MenuItem> items = nonExpiredPublicItems(p.getId());
        List<Dtos.MenuAppearance> appearances = items.stream()
                .map(mi -> {
                    Menu m = menus.findById(mi.getMenuId()).orElse(null);
                    return new Dtos.MenuAppearance(
                            m == null ? "" : m.getMenuKey(),
                            m == null ? "" : m.getName(),
                            mi.getSectionName(), mi.getPrice(), mi.getCurrency(), mi.isAvailable());
                })
                .toList();
        List<Photo> photoList = orderedActiveProductPhotos(p.getRestaurantId(), p.getId());
        List<Dtos.Photo> photoDtos = photoList.stream()
                .map(PublicApiService::toPhotoDto)
                .toList();
        Photo primary = photoList.isEmpty() ? null : photoList.get(0);
        ProductEnrichment enrich = loadEnrichment(p);
        return new Dtos.ProductDetail(
                p.getProductKey(), p.getName(), p.getDescription(),
                p.getWeightText(), p.getWeightGrams(), p.getCategory(), p.getTags(),
                p.getStatus() == null ? null : p.getStatus().name(),
                new Dtos.RestaurantRef(r.getRestaurantKey(), r.getName()),
                appearances, photoDtos,
                primary == null ? null : thumbnailUrl(primary.getPhotoKey()),
                enrich.nutrition(), enrich.ingredients(), enrich.dietary());
    }

    /**
     * Loads the Tier 1A enrichment (nutrition + ingredients + computed
     * dietary) for a product. Used by both menu-detail and product-detail
     * paths so the consumer app sees the same shape regardless of which
     * endpoint it hit.
     */
    private ProductEnrichment loadEnrichment(Product p) {
        Long productId = p.getId();
        ProductNutrition n = nutritions.findById(productId).orElse(null);
        List<ProductIngredient> rows = ingredients.findByIdProductIdOrderByIdPositionAsc(productId);
        Dtos.Nutrition nDto = (n == null) ? null
                : new Dtos.Nutrition(
                        n.getBasis(),
                        n.getEnergyKcal(), n.getFatG(), n.getSatFatG(),
                        n.getCarbsG(), n.getSugarsG(), n.getProteinG(),
                        n.getSaltG(), n.getFiberG(),
                        n.getSourceUrl(),
                        n.getLastVerifiedAt() == null ? null
                                : DateTimeFormatter.ISO_INSTANT.format(n.getLastVerifiedAt()));
        List<Dtos.Ingredient> iDtos = rows.stream()
                .map(pi -> new Dtos.Ingredient(
                        pi.getId().getPosition(),
                        pi.getName(),
                        pi.isAllergen(),
                        pi.getAllergenCode(),
                        pi.getPercentage(),
                        pi.getOriginCountry()))
                .toList();
        List<String> tagList = splitTags(p.getTags());
        DietaryClassifier.Dtos_Dietary d = DietaryClassifier.classify(rows, tagList);
        Dtos.Dietary dDto = new Dtos.Dietary(d.vegan(), d.vegetarian(), d.glutenFree());
        return new ProductEnrichment(nDto, iDtos, dDto);
    }

    private ProductEnrichment loadEnrichment(Long productId) {
        // Fallback for callers that have only the id. Tag info is
        // unknown so dietary classification is ingredient-only.
        return loadEnrichment(products.findById(productId)
                .orElseThrow(() -> new NoSuchElementException("Product gone: " + productId)));
    }

    private static List<String> splitTags(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    /** Triple of (nutrition, ingredients, dietary) for a product. */
    private record ProductEnrichment(Dtos.Nutrition nutrition, List<Dtos.Ingredient> ingredients,
            Dtos.Dietary dietary) {
    }

    private Dtos.ProductSummary toProductSummary(Product p, List<ProductIngredient> ingredientRows) {
        Restaurant r = restaurants.findById(p.getRestaurantId()).orElse(null);
        // best-effort first menu_item's section/price (consumer-friendly compact form)
        List<MenuItem> items = publicItems(p.getId());
        String section = items.isEmpty() ? null : items.get(0).getSectionName();
        BigDecimal price = items.isEmpty() ? null : items.get(0).getPrice();
        String currency = items.isEmpty() ? "RON" : items.get(0).getCurrency();
        boolean available = !items.isEmpty() && items.get(0).isAvailable();
        Photo primary = primaryOrFirstActiveProductPhoto(p.getRestaurantId(), p.getId());
        boolean hasPhoto = primary != null;
        List<Dtos.Ingredient> iDtos = ingredientRows.stream()
                .map(pi -> new Dtos.Ingredient(
                        pi.getId().getPosition(),
                        pi.getName(),
                        pi.isAllergen(),
                        pi.getAllergenCode(),
                        pi.getPercentage(),
                        pi.getOriginCountry()))
                .toList();
        return new Dtos.ProductSummary(
                p.getProductKey(), p.getName(), p.getDescription(),
                r == null ? "" : r.getRestaurantKey(),
                r == null ? "" : r.getName(),
                section, price, currency, p.getWeightText(),
                p.getWeightGrams(), p.getCategory(), p.getTags(),
                available, hasPhoto,
                primary == null ? null : thumbnailUrl(primary.getPhotoKey()),
                primary == null ? null : photoContentUrl(primary.getPhotoKey()),
                iDtos);
    }

    // ------------------------------------------------------------------ URL
    // helpers
    //
    // The photo content and thumbnail endpoints (phase 5) will live at these paths.
    // The DTOs embed these so the consumer has a single source of truth for URLs.

    private List<Photo> orderedActiveProductPhotos(Long restaurantId, Long productId) {
        List<Photo> active = photos.findByRestaurantIdAndProductIdAndStatus(restaurantId, productId,
                PhotoStatus.ACTIVE);
        if (active.size() <= 1)
            return active;
        return active.stream()
                .sorted(Comparator
                        .comparingInt((Photo ph) -> ph.getSourceType() == PhotoSourceType.USER_CONTRIBUTED ? 1 : 0)
                        .thenComparingInt((Photo ph) -> ph.isPrimaryPhoto() ? 0 : 1)
                        .thenComparing(Photo::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    private Photo primaryOrFirstActiveProductPhoto(Long restaurantId, Long productId) {
        List<Photo> active = orderedActiveProductPhotos(restaurantId, productId);
        return active.isEmpty() ? null : active.get(0);
    }

    private static Dtos.Photo toPhotoDto(Photo ph) {
        return new Dtos.Photo(
                ph.getPhotoKey(),
                photoContentUrl(ph.getPhotoKey()),
                thumbnailUrl(ph.getPhotoKey()),
                ph.getAltText(),
                ph.isPrimaryPhoto(),
                ph.getSourceType() == null ? null : ph.getSourceType().name(),
                ph.getCreatedAt());
    }

    public static String photoContentUrl(String photoKey) {
        return "/api/photos/" + photoKey + "/content";
    }

    public static String thumbnailUrl(String photoKey) {
        return "/api/photos/" + photoKey + "/thumbnail";
    }
}
