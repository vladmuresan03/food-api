package com.foodfinder.publicapi;

import com.foodfinder.menu.Menu;
import com.foodfinder.menu.MenuItem;
import com.foodfinder.menu.MenuItemRepository;
import com.foodfinder.menu.MenuRepository;
import com.foodfinder.menu.MenuStatus;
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
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Read-side service for the public API. Composes data from multiple
 * repositories into the DTO shapes consumed by the public controller.
 */
@Service
public class PublicApiService {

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
        if (status != null && status != RestaurantStatus.ACTIVE) return List.of();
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

        if (matched.isEmpty()) return List.of();

        // Batch-compute preview photos and active published product counts (zero N+1).
        java.util.Set<Long> matchedIds = matched.stream().map(Restaurant::getId).collect(java.util.stream.Collectors.toSet());
        java.util.Map<Long, String> previewThumbByRestaurant = new java.util.HashMap<>();
        java.util.Map<Long, Integer> previewRankByRestaurant = new java.util.HashMap<>();
        for (Photo ph : photos.findAll()) {
            if (ph.getStatus() != PhotoStatus.ACTIVE || !matchedIds.contains(ph.getRestaurantId())) continue;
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

        java.util.Set<Long> publishedMenuIds = menus.findAll().stream()
                .filter(m -> m.getStatus() == MenuStatus.PUBLISHED && matchedIds.contains(m.getRestaurantId()))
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
        long productCount = products.findByRestaurantId(r.getId()).stream().filter(this::publicProduct).count();
        List<Menu> published = menus.findByRestaurantIdAndStatus(r.getId(), MenuStatus.PUBLISHED);
        List<Dtos.MenuSummary> menuDtos = published.stream()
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
        return menus.findByRestaurantIdAndStatus(r.getId(), MenuStatus.PUBLISHED).stream()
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
        Restaurant r = restaurants.findById(menu.getRestaurantId())
                .orElseThrow(() -> new NoSuchElementException("Restaurant gone: " + menu.getRestaurantId()));
        if (r.getStatus() != RestaurantStatus.ACTIVE) throw new NoSuchElementException("Restaurant not published");
        List<MenuItem> items = menuItems.findByMenuIdOrderBySortOrderAsc(menu.getId());
        // Group items by section, preserving first-seen order. Each item
        // resolves its product + primary photo. Photo URLs are keyed by
        // photo_key (not product_key).
        Map<String, java.util.List<Dtos.Item>> grouped = new LinkedHashMap<>();
        for (MenuItem mi : items) {
            Product p = products.findById(mi.getProductId()).orElse(null);
            if (p == null || p.getStatus() != ProductStatus.ACTIVE) continue;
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
        List<Dtos.Section> sections = grouped.entrySet().stream()
                .map(e -> new Dtos.Section(e.getKey(), e.getValue()))
                .toList();
        return new Dtos.MenuDetail(
                menu.getMenuKey(), menu.getName(),
                new Dtos.RestaurantRef(r.getRestaurantKey(), r.getName()),
                sections);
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
            if (!publicProduct(p)) continue;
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
                .map(p -> toProductSummary(p, includeDetails ? ingredientRowsByProduct.getOrDefault(p.getId(), List.of()) : List.of()))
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
            if (pi.getId() == null || pi.getName() == null || pi.getName().isBlank()) continue;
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
            if (!name.contains(tok)) return false;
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
            if (!text.contains(tok)) return false;
        }
        return true;
    }

    private static void appendNormalized(StringBuilder target, String raw) {
        if (raw == null || raw.isBlank()) return;
        if (!target.isEmpty()) target.append(' ');
        target.append(normalizeSearchText(raw));
    }

    private static List<String> searchTokens(String q) {
        String norm = normalizeSearchText(q);
        if (norm.isEmpty()) return List.of();
        return java.util.Arrays.stream(norm.split("\\s+"))
                .filter(s -> !s.isEmpty())
                .toList();
    }

    static String normalizeSearchText(String raw) {
        if (raw == null || raw.isBlank()) return "";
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

    private boolean publicMenu(Menu menu) {
        return menu.getStatus() == MenuStatus.PUBLISHED && restaurants.findById(menu.getRestaurantId())
                .map(r -> r.getStatus() == RestaurantStatus.ACTIVE).orElse(false);
    }

    private List<MenuItem> publicItems(Long productId) {
        return menuItems.findByProductId(productId).stream()
                .filter(mi -> menus.findById(mi.getMenuId()).map(this::publicMenu).orElse(false)).toList();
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
        return publicItems(productId).stream().anyMatch(mi ->
                (min == null || (mi.getPrice() != null && mi.getPrice().compareTo(min) >= 0))
                        && (max == null || (mi.getPrice() != null && mi.getPrice().compareTo(max) <= 0)));
    }

    private boolean productAvailable(Long productId) {
        return publicItems(productId).stream().anyMatch(MenuItem::isAvailable);
    }

    public Dtos.ProductDetail productDetail(String productKey) {
        Product p = products.findByProductKey(productKey)
                .filter(this::publicProduct)
                .orElseThrow(() -> new NoSuchElementException("Product not found: " + productKey));
        Restaurant r = restaurants.findById(p.getRestaurantId())
                .orElseThrow(() -> new NoSuchElementException("Restaurant gone: " + p.getRestaurantId()));
        List<MenuItem> items = publicItems(p.getId());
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
        Dtos.Nutrition nDto = (n == null) ? null : new Dtos.Nutrition(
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

    // ------------------------------------------------------------------ URL helpers
    //
    // The photo content and thumbnail endpoints (phase 5) will live at these paths.
    // The DTOs embed these so the consumer has a single source of truth for URLs.

    private List<Photo> orderedActiveProductPhotos(Long restaurantId, Long productId) {
        List<Photo> active = photos.findByRestaurantIdAndProductIdAndStatus(restaurantId, productId, PhotoStatus.ACTIVE);
        if (active.size() <= 1) return active;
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
