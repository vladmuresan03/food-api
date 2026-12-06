package com.foodfinder.admin;

import com.foodfinder.menu.Menu;
import com.foodfinder.menu.MenuFreshness;
import com.foodfinder.menu.MenuItem;
import com.foodfinder.menu.MenuItemRepository;
import com.foodfinder.menu.MenuRepository;
import com.foodfinder.menu.MenuStatus;
import com.foodfinder.menu.MenuType;
import com.foodfinder.product.AllergenCode;
import com.foodfinder.product.Product;
import com.foodfinder.product.ProductIngredient;
import com.foodfinder.product.ProductIngredientId;
import com.foodfinder.product.ProductIngredientRepository;
import com.foodfinder.product.ProductRepository;
import com.foodfinder.product.ProductStatus;
import com.foodfinder.restaurant.Restaurant;
import com.foodfinder.restaurant.RestaurantRepository;
import com.foodfinder.restaurant.RestaurantStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * Idempotent write service for daily / weekly / fixed-lunch menus.
 * Shared by both {@code POST /admin/api/daily-menus} (automation) and
 * {@code /admin/daily-menus} (quick manual paste UI).
 */
@Service
public class DailyMenuAdminService {

    private static final java.util.regex.Pattern SLUG_PATTERN =
            java.util.regex.Pattern.compile("^[a-z0-9]+(?:-[a-z0-9]+)*$");
    private static final java.util.regex.Pattern TRAILING_PRICE =
            java.util.regex.Pattern.compile("(?i)(?:[-–—:]|\\s)+(\\d+(?:[.,]\\d{1,2})?)\\s*(?:lei|ron)\\s*$");
    private static final java.util.regex.Pattern GRAMS_PATTERN =
            java.util.regex.Pattern.compile("(?i)(\\d{2,4})\\s*(?:g|gr|grame|ml)\\b");

    private final RestaurantRepository restaurants;
    private final MenuRepository menus;
    private final ProductRepository products;
    private final MenuItemRepository menuItems;
    private final ProductIngredientRepository ingredients;

    public DailyMenuAdminService(RestaurantRepository restaurants,
                                 MenuRepository menus,
                                 ProductRepository products,
                                 MenuItemRepository menuItems,
                                 ProductIngredientRepository ingredients) {
        this.restaurants = restaurants;
        this.menus = menus;
        this.products = products;
        this.menuItems = menuItems;
        this.ingredients = ingredients;
    }

    @Transactional
    public DailyMenuUpsertResult upsert(DailyMenuUpsertRequest req, String actor) {
        if (req == null || req.restaurant() == null) {
            throw new IllegalArgumentException("restaurant is required");
        }
        String restaurantKey = normalizeSlug(req.restaurant().restaurantKey(), 120);
        if (restaurantKey.isEmpty()) {
            throw new IllegalArgumentException("Invalid restaurant_key");
        }
        String menuKey = normalizeSlug(req.menuKey(), 120);
        if (menuKey.isEmpty()) {
            throw new IllegalArgumentException("Invalid menu_key");
        }
        if (req.validFrom() != null && req.validTo() != null && req.validTo().isBefore(req.validFrom())) {
            throw new IllegalArgumentException("valid_to must not be before valid_from");
        }

        MenuType menuType = req.menuType() != null ? req.menuType() : MenuType.DAILY;
        MenuFreshness freshness = req.freshness() != null ? req.freshness() : MenuFreshness.VERIFIED_TODAY;
        if (menuType == MenuType.DAILY
                && freshness != MenuFreshness.FIXED_LUNCH
                && req.validFrom() == null
                && req.validTo() == null) {
            throw new IllegalArgumentException("DAILY menus require validFrom/validTo unless freshness is FIXED_LUNCH");
        }

        // 1. Upsert restaurant cleanly without wiping curated fields on existing venues.
        Restaurant restaurant = restaurants.findByRestaurantKey(restaurantKey).orElseGet(() -> {
            Restaurant created = new Restaurant();
            created.setRestaurantKey(restaurantKey);
            created.setName(blankOrDefault(req.restaurant().name(), restaurantKey));
            created.setCity(blankOrDefault(req.restaurant().city(), "Cluj-Napoca"));
            created.setStatus(RestaurantStatus.ACTIVE);
            return created;
        });
        boolean isNewRestaurant = restaurant.getId() == null;
        if (isNewRestaurant) {
            restaurant.setName(blankOrDefault(req.restaurant().name(), restaurantKey));
            restaurant.setWebsiteUrl(trimToNull(req.restaurant().websiteUrl()));
            restaurant.setAddressLine(trimToNull(req.restaurant().addressLine()));
            restaurant.setCity(blankOrDefault(req.restaurant().city(), "Cluj-Napoca"));
            restaurant.setLatitude(req.restaurant().latitude());
            restaurant.setLongitude(req.restaurant().longitude());
            restaurant.setStatus(RestaurantStatus.ACTIVE);
        } else {
            if (isBlank(restaurant.getWebsiteUrl()) && !isBlank(req.restaurant().websiteUrl())) {
                restaurant.setWebsiteUrl(req.restaurant().websiteUrl().trim());
            }
            if (isBlank(restaurant.getAddressLine()) && !isBlank(req.restaurant().addressLine())) {
                restaurant.setAddressLine(req.restaurant().addressLine().trim());
            }
            if (restaurant.getLatitude() == null && req.restaurant().latitude() != null) {
                restaurant.setLatitude(req.restaurant().latitude());
            }
            if (restaurant.getLongitude() == null && req.restaurant().longitude() != null) {
                restaurant.setLongitude(req.restaurant().longitude());
            }
            if (restaurant.getStatus() == RestaurantStatus.DRAFT) {
                restaurant.setStatus(RestaurantStatus.ACTIVE);
            }
        }
        restaurant.setUpdatedBy(actor);
        restaurant = restaurants.saveAndFlush(restaurant);

        // 2. Upsert menu.
        Menu menu = menus.findByMenuKey(menuKey).orElseGet(() -> {
            Menu m = new Menu();
            m.setMenuKey(menuKey);
            return m;
        });
        if (menu.getId() != null && !restaurant.getId().equals(menu.getRestaurantId())) {
            throw new IllegalArgumentException(
                    "menu_key '" + menuKey + "' belongs to another restaurant");
        }
        menu.setRestaurantId(restaurant.getId());
        menu.setName(truncate(req.menuName().trim(), 200));
        menu.setMenuType(menuType);
        menu.setFreshness(freshness);
        menu.setServingHours(truncate(trimToNull(req.servingHours()), 80));
        if (req.sourceUrl() != null) {
            menu.setSourceUrl(trimToNull(req.sourceUrl()));
        }
        menu.setValidFrom(req.validFrom());
        menu.setValidTo(req.validTo());
        MenuStatus targetStatus = req.status() != null ? req.status() : MenuStatus.PUBLISHED;
        menu.setStatus(targetStatus);
        if (targetStatus == MenuStatus.PUBLISHED && menu.getPublishedAt() == null) {
            menu.setPublishedAt(Instant.now());
        }
        menu.setUpdatedBy(actor);
        menu = menus.saveAndFlush(menu);

        // 3. Optionally replace menu items + upsert stable products & ingredients.
        boolean replaceItems = req.replaceItems() == null || req.replaceItems();
        int itemCount;
        if (replaceItems) {
            List<DailyItemUpsert> incoming = req.items() == null ? List.of() : req.items();
            menuItems.deleteByMenuId(menu.getId());
            Set<Long> seenProductIds = new HashSet<>();
            int sortIndex = 0;
            for (DailyItemUpsert itemReq : incoming) {
                if (itemReq == null || isBlank(itemReq.name())) continue;
                String baseProductKey = !isBlank(itemReq.productKey())
                        ? normalizeSlug(itemReq.productKey(), 160)
                        : normalizeSlug(restaurantKey + "-" + itemReq.name(), 160);
                if (baseProductKey.isEmpty()) {
                    baseProductKey = normalizeSlug(restaurantKey + "-item-" + (sortIndex + 1), 160);
                }

                Product product = upsertProductForRestaurant(
                        restaurant.getId(), restaurantKey, baseProductKey, itemReq, actor);
                if (!seenProductIds.add(product.getId())) {
                    continue;
                }

                if (itemReq.ingredients() != null && !itemReq.ingredients().isEmpty()) {
                    replaceProductIngredients(product.getId(), itemReq.ingredients());
                }

                MenuItem mi = new MenuItem();
                mi.setMenuId(menu.getId());
                mi.setProductId(product.getId());
                mi.setRestaurantId(restaurant.getId());
                mi.setSectionName(truncate(blankOrDefault(itemReq.sectionName(), "Meniul zilei"), 200));
                mi.setPrice(itemReq.price());
                mi.setCurrency(normalizeCurrency(itemReq.currency()));
                mi.setAvailable(itemReq.available() == null || itemReq.available());
                mi.setSortOrder(itemReq.sortOrder() != null ? Math.max(0, itemReq.sortOrder()) : sortIndex);
                mi.setUpdatedBy(actor);
                menuItems.save(mi);
                sortIndex++;
            }
            menuItems.flush();
            itemCount = seenProductIds.size();
        } else {
            itemCount = (int) menuItems.countByMenuId(menu.getId());
        }

        return new DailyMenuUpsertResult(
                restaurant.getRestaurantKey(),
                restaurant.getName(),
                menu.getMenuKey(),
                menu.getName(),
                menu.getMenuType().name(),
                menu.getFreshness() == null ? null : menu.getFreshness().name(),
                menu.getServingHours(),
                menu.getStatus().name(),
                menu.getValidFrom(),
                menu.getValidTo(),
                itemCount);
    }

    @Transactional
    public void archiveMenu(String menuKey, String actor) {
        Menu menu = menus.findByMenuKey(menuKey)
                .orElseThrow(() -> new NoSuchElementException("Menu not found: " + menuKey));
        menu.setStatus(MenuStatus.ARCHIVED);
        menu.setUpdatedBy(actor);
        menus.save(menu);
    }

    public List<DailyMenuAdminRow> listLunchMenus() {
        Map<Long, Restaurant> byId = new HashMap<>();
        for (Restaurant r : restaurants.findAll()) {
            byId.put(r.getId(), r);
        }
        return menus.findAll().stream()
                .filter(m -> m.getMenuType() == MenuType.DAILY
                        || m.getMenuType() == MenuType.WEEKLY
                        || m.getFreshness() != null)
                .sorted(Comparator
                        .comparing(Menu::getValidFrom, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Menu::getUpdatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(m -> {
                    Restaurant r = byId.get(m.getRestaurantId());
                    return new DailyMenuAdminRow(
                            m.getMenuKey(),
                            m.getName(),
                            r == null ? "" : r.getRestaurantKey(),
                            r == null ? "" : r.getName(),
                            m.getMenuType() == null ? null : m.getMenuType().name(),
                            m.getFreshness() == null ? null : m.getFreshness().name(),
                            m.getServingHours(),
                            m.getStatus() == null ? null : m.getStatus().name(),
                            m.getValidFrom(),
                            m.getValidTo(),
                            m.getSourceUrl(),
                            m.getUpdatedAt(),
                            (int) menuItems.countByMenuId(m.getId()));
                })
                .toList();
    }

    /**
     * Parses quick-entry lines pasted from Facebook / chalkboard / WhatsApp.
     * Supports optional {@code ## Section} headers and lines formatted as:
     * {@code Dish name | price | weight | ingredient1, ingredient2}
     * or simply {@code Dish name - 36 lei}.
     */
    public static List<DailyItemUpsert> parseQuickLines(String rawText, BigDecimal defaultPrice) {
        if (rawText == null || rawText.isBlank()) return List.of();
        List<DailyItemUpsert> out = new ArrayList<>();
        String currentSection = "Meniul zilei";
        int order = 0;
        for (String rawLine : rawText.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("##")) {
                String heading = line.replaceFirst("^#+\\s*", "").trim();
                if (!heading.isEmpty()) currentSection = heading;
                continue;
            }
            if (line.contains("|")) {
                String[] parts = line.split("\\|");
                String name = parts[0].trim();
                if (name.isEmpty()) continue;
                BigDecimal price = parts.length > 1 ? parsePrice(parts[1]) : null;
                if (price == null) price = defaultPrice;
                String weight = parts.length > 2 ? trimToNull(parts[2]) : null;
                List<IngredientUpsert> ingList = parts.length > 3 ? parseIngredientCsv(parts[3]) : List.of();
                out.add(new DailyItemUpsert(
                        null, name, currentSection, null,
                        price, "RON", weight, parseGrams(weight),
                        currentSection, null, true, order++, ingList));
            } else {
                String name = line;
                BigDecimal price = defaultPrice;
                Matcher pm = TRAILING_PRICE.matcher(line);
                if (pm.find()) {
                    price = parsePrice(pm.group(1));
                    name = line.substring(0, pm.start()).trim();
                }
                if (name.isEmpty()) continue;
                out.add(new DailyItemUpsert(
                        null, name, currentSection, null,
                        price, "RON", null, parseGrams(name),
                        currentSection, null, true, order++, List.of()));
            }
        }
        return out;
    }

    private Product upsertProductForRestaurant(Long restaurantId,
                                               String restaurantKey,
                                               String candidateKey,
                                               DailyItemUpsert itemReq,
                                               String actor) {
        String key = candidateKey;
        Product existing = products.findByProductKey(key).orElse(null);
        if (existing != null && !restaurantId.equals(existing.getRestaurantId())) {
            key = normalizeSlug(restaurantKey + "-" + candidateKey, 160);
            existing = products.findByProductKey(key).orElse(null);
        }
        Product p = (existing != null) ? existing : new Product();
        if (existing == null) {
            p.setProductKey(key);
            p.setRestaurantId(restaurantId);
        }
        p.setName(truncate(itemReq.name().trim(), 250));
        if (itemReq.description() != null) {
            p.setDescription(trimToNull(itemReq.description()));
        }
        if (itemReq.weightText() != null) {
            p.setWeightText(truncate(trimToNull(itemReq.weightText()), 100));
        }
        if (itemReq.weightGrams() != null) {
            p.setWeightGrams(itemReq.weightGrams());
        } else if (p.getWeightGrams() == null && !isBlank(itemReq.weightText())) {
            p.setWeightGrams(parseGrams(itemReq.weightText()));
        }
        if (!isBlank(itemReq.category())) {
            p.setCategory(truncate(itemReq.category().trim(), 60));
        } else if (isBlank(p.getCategory()) && !isBlank(itemReq.sectionName())) {
            p.setCategory(truncate(itemReq.sectionName().trim(), 60));
        }
        if (itemReq.tags() != null) {
            p.setTags(truncate(trimToNull(itemReq.tags()), 250));
        }
        p.setStatus(ProductStatus.ACTIVE);
        p.setUpdatedBy(actor);
        return products.saveAndFlush(p);
    }

    private void replaceProductIngredients(Long productId, List<IngredientUpsert> incoming) {
        ingredients.deleteByProductId(productId);
        short pos = 1;
        for (IngredientUpsert ing : incoming) {
            if (ing == null || isBlank(ing.name())) continue;
            String code = trimToNull(ing.allergenCode());
            if (code != null) {
                code = code.toLowerCase(Locale.ROOT);
                if (!AllergenCode.ALL_CODES.contains(code)) {
                    code = null;
                }
            }
            boolean isAllergen = Boolean.TRUE.equals(ing.isAllergen()) || code != null;
            ProductIngredient row = new ProductIngredient();
            row.setId(new ProductIngredientId(productId, pos++));
            row.setName(truncate(ing.name().trim(), 200));
            row.setAllergen(isAllergen);
            row.setAllergenCode(code);
            ingredients.save(row);
        }
        ingredients.flush();
    }

    private static List<IngredientUpsert> parseIngredientCsv(String csv) {
        if (isBlank(csv)) return List.of();
        List<IngredientUpsert> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            String name = part.trim();
            if (!name.isEmpty()) {
                out.add(new IngredientUpsert(name, false, null));
            }
        }
        return out;
    }

    private static BigDecimal parsePrice(String raw) {
        if (isBlank(raw)) return null;
        String cleaned = raw.replaceAll("(?i)(lei|ron|\\s)", "").replace(',', '.');
        try {
            BigDecimal bd = new BigDecimal(cleaned);
            return bd.compareTo(BigDecimal.ZERO) >= 0 ? bd : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Integer parseGrams(String text) {
        if (isBlank(text)) return null;
        Matcher m = GRAMS_PATTERN.matcher(text);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String normalizeCurrency(String raw) {
        if (isBlank(raw)) return "RON";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return upper.matches("^[A-Z]{3}$") ? upper : "RON";
    }

    public static String normalizeSlug(String raw, int maxLen) {
        if (raw == null) return "";
        String decomposed = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKD);
        StringBuilder sb = new StringBuilder();
        boolean prevDash = true;
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            if (Character.getType(c) == Character.NON_SPACING_MARK) continue;
            char lower = Character.toLowerCase(c);
            if ((lower >= 'a' && lower <= 'z') || (lower >= '0' && lower <= '9')) {
                sb.append(lower);
                prevDash = false;
            } else if (!prevDash) {
                sb.append('-');
                prevDash = true;
            }
        }
        String slug = sb.toString().replaceAll("^-+|-+$", "");
        if (slug.length() > maxLen) {
            slug = slug.substring(0, maxLen).replaceAll("-+$", "");
        }
        return SLUG_PATTERN.matcher(slug).matches() ? slug : "";
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String trimToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String blankOrDefault(String s, String fallback) {
        return isBlank(s) ? fallback : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max).trim();
    }

    public record DailyMenuUpsertRequest(
            @NotNull @Valid RestaurantUpsert restaurant,
            @NotBlank @Pattern(regexp = "^[a-z0-9]+(?:-[a-z0-9]+)*$") String menuKey,
            @NotBlank String menuName,
            MenuType menuType,
            MenuFreshness freshness,
            String servingHours,
            String sourceUrl,
            LocalDate validFrom,
            LocalDate validTo,
            MenuStatus status,
            Boolean replaceItems,
            List<@Valid DailyItemUpsert> items) {
    }

    public record RestaurantUpsert(
            @NotBlank @Pattern(regexp = "^[a-z0-9]+(?:-[a-z0-9]+)*$") String restaurantKey,
            String name,
            String addressLine,
            String city,
            BigDecimal latitude,
            BigDecimal longitude,
            String websiteUrl) {
    }

    public record DailyItemUpsert(
            String productKey,
            @NotBlank String name,
            String sectionName,
            String description,
            BigDecimal price,
            String currency,
            String weightText,
            Integer weightGrams,
            String category,
            String tags,
            Boolean available,
            Integer sortOrder,
            List<IngredientUpsert> ingredients) {
    }

    public record IngredientUpsert(
            @NotBlank String name,
            Boolean isAllergen,
            String allergenCode) {
    }

    public record DailyMenuUpsertResult(
            String restaurantKey,
            String restaurantName,
            String menuKey,
            String menuName,
            String menuType,
            String freshness,
            String servingHours,
            String status,
            LocalDate validFrom,
            LocalDate validTo,
            int itemCount) {
    }

    public record DailyMenuAdminRow(
            String menuKey,
            String menuName,
            String restaurantKey,
            String restaurantName,
            String menuType,
            String freshness,
            String servingHours,
            String status,
            LocalDate validFrom,
            LocalDate validTo,
            String sourceUrl,
            Instant updatedAt,
            int itemCount) {
    }
}
