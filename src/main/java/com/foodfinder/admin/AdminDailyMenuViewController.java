package com.foodfinder.admin;

import com.foodfinder.menu.MenuFreshness;
import com.foodfinder.menu.MenuStatus;
import com.foodfinder.menu.MenuType;
import com.foodfinder.publicapi.PublicApiService;
import com.foodfinder.restaurant.Restaurant;
import com.foodfinder.restaurant.RestaurantRepository;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;

/**
 * Quick server-rendered admin surface for publishing daily lunch menus
 * (especially for Cluj restaurants that only post on Facebook or chalkboards).
 */
@Controller
@RequestMapping("/admin/daily-menus")
public class AdminDailyMenuViewController {

    private final DailyMenuAdminService service;
    private final DailySyncStatusService syncStatus;
    private final RestaurantRepository restaurants;

    public AdminDailyMenuViewController(DailyMenuAdminService service,
                                        DailySyncStatusService syncStatus,
                                        RestaurantRepository restaurants) {
        this.service = service;
        this.syncStatus = syncStatus;
        this.restaurants = restaurants;
    }

    @GetMapping
    public String page(Model model) {
        LocalDate today = PublicApiService.todayBucharest();
        List<Restaurant> allRestaurants = restaurants.findAll().stream()
                .sorted(Comparator.comparing(Restaurant::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
        model.addAttribute("today", today.toString());
        model.addAttribute("restaurants", allRestaurants);
        model.addAttribute("lunchMenus", service.listLunchMenus());
        model.addAttribute("syncStatus", syncStatus.readStatus());
        model.addAttribute("freshnessValues", MenuFreshness.values());
        return "admin/daily-menus";
    }

    @PostMapping
    public String quickPublish(
            @RequestParam(required = false) String restaurantKey,
            @RequestParam(required = false) String newRestaurantKey,
            @RequestParam(required = false) String newRestaurantName,
            @RequestParam(required = false) String newRestaurantAddress,
            @RequestParam(required = false) String menuName,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validTo,
            @RequestParam(required = false) MenuFreshness freshness,
            @RequestParam(required = false) String servingHours,
            @RequestParam(required = false) String sourceUrl,
            @RequestParam(required = false) BigDecimal defaultPrice,
            @RequestParam String lines,
            Authentication auth,
            RedirectAttributes ra) {
        try {
            String effectiveRestaurantKey = (newRestaurantKey != null && !newRestaurantKey.isBlank())
                    ? DailyMenuAdminService.normalizeSlug(newRestaurantKey, 120)
                    : (restaurantKey == null ? "" : restaurantKey.trim());
            if (effectiveRestaurantKey.isEmpty()) {
                throw new IllegalArgumentException("Alege un restaurant existent sau completează cheia unui restaurant nou.");
            }
            LocalDate effectiveFrom = (validFrom != null) ? validFrom : PublicApiService.todayBucharest();
            LocalDate effectiveTo = (validTo != null) ? validTo : effectiveFrom;
            MenuFreshness effectiveFreshness = (freshness != null) ? freshness : MenuFreshness.VERIFIED_TODAY;
            MenuType menuType = (effectiveFreshness == MenuFreshness.FIXED_LUNCH) ? MenuType.PERMANENT : MenuType.DAILY;

            List<DailyMenuAdminService.DailyItemUpsert> items =
                    DailyMenuAdminService.parseQuickLines(lines, defaultPrice);
            if (items.isEmpty()) {
                throw new IllegalArgumentException("Adaugă cel puțin un preparat (o linie per preparat).");
            }

            String effectiveMenuKey = (effectiveFreshness == MenuFreshness.FIXED_LUNCH)
                    ? DailyMenuAdminService.normalizeSlug(effectiveRestaurantKey + "-pranz-fix", 120)
                    : DailyMenuAdminService.normalizeSlug(effectiveRestaurantKey + "-meniul-zilei-" + effectiveFrom, 120);
            String effectiveMenuName = (menuName != null && !menuName.isBlank())
                    ? menuName.trim()
                    : (effectiveFreshness == MenuFreshness.FIXED_LUNCH ? "Meniu de prânz" : "Meniul zilei");

            DailyMenuAdminService.DailyMenuUpsertRequest req = new DailyMenuAdminService.DailyMenuUpsertRequest(
                    new DailyMenuAdminService.RestaurantUpsert(
                            effectiveRestaurantKey,
                            (newRestaurantName != null && !newRestaurantName.isBlank()) ? newRestaurantName.trim() : effectiveRestaurantKey,
                            newRestaurantAddress,
                            "Cluj-Napoca",
                            null,
                            null,
                            sourceUrl),
                    effectiveMenuKey,
                    effectiveMenuName,
                    menuType,
                    effectiveFreshness,
                    servingHours,
                    sourceUrl,
                    (effectiveFreshness == MenuFreshness.FIXED_LUNCH && validFrom == null) ? null : effectiveFrom,
                    (effectiveFreshness == MenuFreshness.FIXED_LUNCH && validTo == null) ? null : effectiveTo,
                    MenuStatus.PUBLISHED,
                    true,
                    items);

            DailyMenuAdminService.DailyMenuUpsertResult result =
                    service.upsert(req, auth == null ? "admin" : auth.getName());
            ra.addFlashAttribute("success",
                    "Publicat " + result.menuKey() + " (" + result.itemCount() + " preparate, "
                            + result.restaurantName() + ").");
        } catch (Exception ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/daily-menus";
    }

    @PostMapping("/{menuKey}/archive")
    public String archive(@PathVariable String menuKey, Authentication auth, RedirectAttributes ra) {
        try {
            service.archiveMenu(menuKey, auth == null ? "admin" : auth.getName());
            ra.addFlashAttribute("success", "Arhivat meniul " + menuKey + ".");
        } catch (Exception ex) {
            ra.addFlashAttribute("error", ex.getMessage());
        }
        return "redirect:/admin/daily-menus";
    }
}
