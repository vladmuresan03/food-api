package com.foodfinder.catalogv1;

import com.foodfinder.menu.*;
import com.foodfinder.discovery.Geography;
import com.foodfinder.personal.Input;
import com.foodfinder.restrictions.*;
import com.foodfinder.product.*;
import com.foodfinder.restaurant.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/** Read-only compatibility projection. Unknown source facts remain unknown. */
@RestController
@RequestMapping("/v1")
@Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ, noRollbackFor = NoSuchElementException.class)
public class CatalogController {
    private final RestaurantRepository restaurants;
    private final MenuRepository menus;
    private final MenuItemRepository items;
    private final ProductRepository products;
    private final OfferEvidenceStore evidenceStore;
    private final Geography geography;
    public CatalogController(RestaurantRepository restaurants, MenuRepository menus,
                             MenuItemRepository items, ProductRepository products, OfferEvidenceStore evidenceStore, Geography geography) {
        this.restaurants = restaurants; this.menus = menus; this.items = items; this.products = products; this.evidenceStore = evidenceStore; this.geography=geography;
    }
    static Map<String,Object> fields(Object... values) {
        Map<String,Object> result = new LinkedHashMap<>();
        for (int i=0; i<values.length; i+=2) result.put((String) values[i], values[i+1]);
        return result;
    }
    @GetMapping("/neighborhoods")
    public Object neighborhoods() { return fields("neighborhoods", geography.neighborhoods()); }

    @GetMapping("/restaurants/{restaurant_id}")
    public Object restaurant(@PathVariable("restaurant_id") String key) {
        Restaurant r = restaurantFor(key);
        return fields("restaurant_id", key, "name", r.getName(), "description", null,
                "cuisines", List.of(), "locations", List.of(location(r)));
    }
    private Restaurant restaurantFor(String key) {
        return restaurants.findByRestaurantKey(key).filter(r -> r.getStatus()==RestaurantStatus.ACTIVE)
                .orElseThrow(NoSuchElementException::new);
    }
    private Map<String,Object> location(Restaurant r) {
        var neighborhood=geography.neighborhood(r.getId());
        return fields("location_id", "loc_"+r.getRestaurantKey(), "restaurant_id", r.getRestaurantKey(),
                "restaurant_name", r.getName(), "name", r.getName(), "address", r.getAddressLine(),
                "neighborhood_id", neighborhood.get("id"), "neighborhood_name", neighborhood.get("name"), "lat", r.getLatitude(),
                "lng", r.getLongitude(), "open_now", null, "hours_today", null);
    }
    private boolean visible(Menu m) {
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Bucharest"));
        return m.getStatus()==MenuStatus.PUBLISHED && (m.getValidFrom()==null || !today.isBefore(m.getValidFrom()))
                && (m.getValidTo()==null || !today.isAfter(m.getValidTo()));
    }
    @GetMapping("/locations/{location_id}/menu")
    public Object menu(@PathVariable("location_id") String key, @RequestParam Map<String,String> query) {
        var context=geography.queryContext(query);
        var origin=geography.origin(context.get("origin"));
        Integer max=context.get("max_walk_min")==null?null:Input.integer(context.get("max_walk_min"),"max_walk_min",3,45);
        if(context.get("budget_lei")!=null)Input.money(context.get("budget_lei"),"budget_lei");
        if(context.get("moods")!=null)for(String mood:Input.strings(context.get("moods"),"moods",3,30))Input.choice(mood,"moods","light","hearty","spicy","surprise");
        if (!key.startsWith("loc_")) throw new NoSuchElementException();
        Restaurant r = restaurantFor(key.substring(4));
        Map<String,List<Object>> sections = new LinkedHashMap<>();
        menus.findByRestaurantIdAndStatus(r.getId(),MenuStatus.PUBLISHED).stream()
                .filter(this::visible).sorted(Comparator.comparing(Menu::getMenuKey)).forEach(m -> {
            for (MenuItem item : items.findByMenuIdOrderBySortOrderAsc(m.getId())) {
                products.findById(item.getProductId()).filter(p -> p.getStatus()==ProductStatus.ACTIVE)
                    .filter(p -> Objects.equals(p.getRestaurantId(),r.getId()))
                    .ifPresent(p -> sections.computeIfAbsent(item.getSectionName(), ignored -> new ArrayList<>())
                        .add(summary(item,p,r)));
            }
        });
        return fields("location",location(r),"walk",geography.walk(origin,r.getLatitude(),r.getLongitude(),max),"freshness",freshness(),"sections",
                sections.entrySet().stream().map(e -> fields("name",e.getKey(),"offers",e.getValue())).toList());
    }
    @GetMapping("/offers/{offer_id}")
    public Object offer(@PathVariable("offer_id") String key, @RequestParam Map<String,String> query) {
        var context=geography.queryContext(query);
        var origin=geography.origin(context.get("origin"));
        Integer max=context.get("max_walk_min")==null?null:Input.integer(context.get("max_walk_min"),"max_walk_min",3,45);
        if(context.get("budget_lei")!=null)Input.money(context.get("budget_lei"),"budget_lei");
        if(context.get("moods")!=null)for(String mood:Input.strings(context.get("moods"),"moods",3,30))Input.choice(mood,"moods","light","hearty","spicy","surprise");
        if (!key.matches("of_[1-9][0-9]*")) throw new NoSuchElementException();
        long id;
        try { id=Long.parseLong(key.substring(3)); } catch (NumberFormatException e) { throw new NoSuchElementException(); }
        MenuItem item=items.findById(id).orElseThrow(NoSuchElementException::new);
        Menu m=menus.findById(item.getMenuId()).filter(this::visible).orElseThrow(NoSuchElementException::new);
        Restaurant r=restaurants.findById(m.getRestaurantId()).filter(x -> x.getStatus()==RestaurantStatus.ACTIVE)
                .orElseThrow(NoSuchElementException::new);
        Product p=products.findById(item.getProductId()).filter(x -> x.getStatus()==ProductStatus.ACTIVE)
                .filter(x -> Objects.equals(x.getRestaurantId(), r.getId())).orElseThrow(NoSuchElementException::new);
        OfferEvidence evidence=evidenceStore.read(item.getId());
        Map<String,Object> result=summary(item,p,r,evidence);
        String recipe="rec_"+key;
        result.putAll(fields("recipe_id",recipe,"description",p.getDescription(),"location",location(r),
                "recipe",fields("recipe_id",recipe,"ingredients",evidence.ingredients(),"spice_level",item.getSpiceLevel(),
                    "diet_tags",evidence.claims().stream().filter(c -> c.kind().equals("diet") && c.status().equals("present")).map(OfferEvidence.Claim::code).toList(),"source",evidence.source(),"verified_at",evidence.verifiedAt(),"completeness",evidence.completeness()),
                "allergens",ALLERGENS.stream().map(a -> fields("code",a,"status",evidence.status("allergen",a),"source",evidence.status("allergen",a).equals("unknown")?null:evidence.source(),"verified_at",evidence.status("allergen",a).equals("unknown")?null:evidence.verifiedAt())).toList(),
                "freshness",freshness()));
        result.put("walk",geography.walk(origin,r.getLatitude(),r.getLongitude(),max));
        return result;
    }
    private Map<String,Object> summary(MenuItem item, Product p, Restaurant r) {
        return summary(item,p,r,evidenceStore.read(item.getId()));
    }
    private Map<String,Object> summary(MenuItem item, Product p, Restaurant r, OfferEvidence evidence) {
        return fields("offer_id","of_"+item.getId(),"dish_id",p.getProductKey(),"dish_name",p.getName(),
                "restaurant_name",r.getName(),"location_id","loc_"+r.getRestaurantKey(),"neighborhood_name",geography.neighborhood(r.getId()).get("name"),
                "price_lei", "RON".equals(item.getCurrency()) && item.getPrice()!=null ? item.getPrice().setScale(2).toPlainString():null,
                "portion_g",p.getWeightGrams(),"includes",null,"availability",item.isAvailable()?"available":"unknown",
                "open_now",null,"image_url",null,"lat",r.getLatitude(),"lng",r.getLongitude(),"walk",null,
                "allergen_flags",ALLERGENS.stream().filter(a -> evidence.status("allergen",a).equals("present")).toList(),"unverified_allergens",List.of(),"reasons",List.of());
    }
    private static final List<String> ALLERGENS=List.of("gluten","lactate","oua","peste","crustacee","fructe_cu_coaja","arahide","soia","susan","mustar","telina","lupin","moluste","sulfiti");
    private static Object freshness() { return fields("checked_at",null,"staleness","unknown"); }
    public List<Map<String,Object>> candidates() {
        var result=new ArrayList<Map<String,Object>>();
        for(var item:items.findAll())try {
            @SuppressWarnings("unchecked") var detail=(Map<String,Object>)offer("of_"+item.getId(),Map.of());
            result.add(detail);
        }catch(NoSuchElementException ignored) { /* unpublished/inactive candidates are not public */ }
        return result;
    }
    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Object> missing() { return ResponseEntity.status(404).body(fields("error",fields("code","not_found","message_ro","Nu găsim ce ai cerut.","field",null))); }
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> invalid() { return ResponseEntity.unprocessableEntity().body(fields("error",fields("code","validation_error","message_ro","Contextul nu este disponibil în această versiune de catalog.","field","query"))); }
}
