package com.foodfinder.publicapi;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Public, server-rendered share pages with Open Graph metadata for rich previews
 * on WhatsApp, Telegram, iMessage, and web browsers without the mobile app.
 */
@Controller
public class PublicShareController {

    private final PublicApiService service;
    private final String publicBaseUrl;

    public PublicShareController(
            PublicApiService service,
            @Value("${foodfinder.public-base-url:https://food.treloc.com}") String publicBaseUrl) {
        this.service = service;
        this.publicBaseUrl = stripTrailingSlash(publicBaseUrl);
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

        model.addAttribute("restaurants", restaurants);
        model.addAttribute("totalProducts", totalProducts);
        model.addAttribute("ogTitle", "FoodFinder Cluj · Meniuri și restaurante reale din Cluj-Napoca");
        model.addAttribute("ogDescription", restaurants.size() + " restaurante și " + totalProducts
                + " preparate cu prețuri și ingrediente din Cluj-Napoca.");
        model.addAttribute("ogImageUrl", absoluteUrl(firstPreview));
        model.addAttribute("canonicalUrl", publicBaseUrl + "/r");
        return "public/restaurants-index";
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

        model.addAttribute("dish", dish);
        model.addAttribute("restaurant", restaurant);
        model.addAttribute("priceLabel", priceLabel);
        model.addAttribute("weightLabel", weightLabel);
        model.addAttribute("sectionName", primaryAppearance != null ? primaryAppearance.section() : null);
        model.addAttribute("photoUrl", photoPath);
        model.addAttribute("allergenLabels", allergenLabels);
        model.addAttribute("mapsUrl", mapsUrl);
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

        java.util.Map<String, String> itemPrices = new java.util.HashMap<>();
        for (Dtos.MenuDetail menu : menuDetails) {
            for (Dtos.Section section : menu.sections()) {
                for (Dtos.Item item : section.items()) {
                    String formatted = formatPrice(item.price(), item.currency());
                    if (formatted != null) {
                        itemPrices.putIfAbsent(item.productKey(), formatted);
                    }
                }
            }
        }

        model.addAttribute("restaurant", restaurant);
        model.addAttribute("menuDetails", menuDetails);
        model.addAttribute("itemPrices", itemPrices);
        model.addAttribute("highlightedDish", highlightedDish);
        model.addAttribute("highlightedPrice", highlightedPrice);
        model.addAttribute("mapsUrl", buildMapsUrl(restaurant));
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
}
