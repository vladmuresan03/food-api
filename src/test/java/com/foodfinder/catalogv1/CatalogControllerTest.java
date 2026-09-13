package com.foodfinder.catalogv1;

import com.foodfinder.menu.*;
import com.foodfinder.product.*;
import com.foodfinder.restaurant.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CatalogControllerTest {
    RestaurantRepository restaurants=mock(RestaurantRepository.class);
    MenuRepository menus=mock(MenuRepository.class);
    MenuItemRepository items=mock(MenuItemRepository.class);
    ProductRepository products=mock(ProductRepository.class);
    com.foodfinder.restrictions.OfferEvidenceStore evidence=mock(com.foodfinder.restrictions.OfferEvidenceStore.class);
    com.foodfinder.discovery.Geography geography=mock(com.foodfinder.discovery.Geography.class);
    MockMvc mvc;
    Menu menu=new Menu(); MenuItem item=new MenuItem(); Product product=new Product(); Restaurant restaurant=new Restaurant();
    @BeforeEach void setup() {
        when(geography.queryContext(anyMap())).thenAnswer(call -> { if(!((Map<?,?>)call.getArgument(0)).isEmpty())throw new IllegalArgumentException(); return Map.of(); });
        when(geography.walk(any(),any(),any(),any())).thenReturn(null);
        when(geography.neighborhood(anyLong())).thenReturn(Map.of());
        when(evidence.read(anyLong())).thenReturn(com.foodfinder.restrictions.OfferEvidence.unknown());
        restaurant.setRestaurantKey("demo"); restaurant.setName("Demo"); restaurant.setStatus(RestaurantStatus.ACTIVE);
        ReflectionTestUtils.setField(restaurant,"id",1L);
        menu.setRestaurantId(1L); menu.setStatus(MenuStatus.PUBLISHED); menu.setMenuKey("main");
        ReflectionTestUtils.setField(menu,"id",2L);
        item.setMenuId(2L); item.setProductId(3L); item.setRestaurantId(1L); item.setPrice(new BigDecimal("42.50"));
        ReflectionTestUtils.setField(item,"id",4L);
        product.setRestaurantId(1L); product.setProductKey("dish"); product.setName("Dish"); product.setStatus(ProductStatus.ACTIVE);
        when(restaurants.findById(1L)).thenReturn(Optional.of(restaurant));
        when(restaurants.findByRestaurantKey("demo")).thenReturn(Optional.of(restaurant));
        when(menus.findById(2L)).thenReturn(Optional.of(menu));
        when(menus.findByRestaurantIdAndStatus(1L,MenuStatus.PUBLISHED)).thenReturn(List.of(menu));
        when(items.findById(4L)).thenReturn(Optional.of(item));
        when(items.findByMenuIdOrderBySortOrderAsc(2L)).thenReturn(List.of(item));
        when(products.findById(3L)).thenReturn(Optional.of(product));
        mvc=MockMvcBuilders.standaloneSetup(new CatalogController(restaurants,menus,items,products,evidence,geography)).build();
    }
    @Test void exactPriceAndStableIdentity() throws Exception {
        mvc.perform(get("/v1/offers/of_4")).andExpect(status().isOk()).andExpect(jsonPath("$.price_lei").value("42.50"))
            .andExpect(jsonPath("$.offer_id").value("of_4")).andExpect(jsonPath("$.recipe.completeness").value("unknown"))
            .andExpect(jsonPath("$.allergens.length()").value(14)).andExpect(jsonPath("$.allergens[0].status").value("unknown"));
        item.setPrice(new BigDecimal("43.75"));
        mvc.perform(get("/v1/offers/of_4")).andExpect(jsonPath("$.offer_id").value("of_4"))
            .andExpect(jsonPath("$.price_lei").value("43.75"));
    }
    @Test void menuUsesSameOfferIdentity() throws Exception {
        mvc.perform(get("/v1/locations/loc_demo/menu")).andExpect(status().isOk())
            .andExpect(jsonPath("$.sections[0].offers[0].offer_id").value("of_4"));
        mvc.perform(get("/v1/restaurants/demo")).andExpect(status().isOk())
            .andExpect(jsonPath("$.locations[0].location_id").value("loc_demo"));
        mvc.perform(get("/v1/neighborhoods")).andExpect(jsonPath("$.neighborhoods").isEmpty());
    }
    @Test void hidesDraftArchivedAndExpired() throws Exception {
        menu.setStatus(MenuStatus.DRAFT);
        mvc.perform(get("/v1/offers/of_4")).andExpect(status().isNotFound());
        menu.setStatus(MenuStatus.PUBLISHED); menu.setValidTo(java.time.LocalDate.of(2000,1,1));
        mvc.perform(get("/v1/offers/of_4")).andExpect(status().isNotFound());
        menu.setValidTo(null); product.setStatus(ProductStatus.ARCHIVED);
        mvc.perform(get("/v1/offers/of_4")).andExpect(status().isNotFound());
        product.setStatus(ProductStatus.ACTIVE); restaurant.setStatus(RestaurantStatus.ARCHIVED);
        mvc.perform(get("/v1/restaurants/demo")).andExpect(status().isNotFound());
    }
    @Test void invalidIdsAndUnsupportedContext() throws Exception {
        mvc.perform(get("/v1/offers/of_999999999999999999999999")).andExpect(status().isNotFound());
        mvc.perform(get("/v1/offers/nope")).andExpect(status().isNotFound());
        mvc.perform(get("/v1/offers/of_4?lat=46.7")).andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.error.code").value("validation_error"));
    }
    @Test void missingAndForeignCurrencyAreNotZeroLei() throws Exception {
        item.setPrice(null);
        mvc.perform(get("/v1/offers/of_4")).andExpect(jsonPath("$.price_lei").isEmpty());
        item.setPrice(new BigDecimal("10")); item.setCurrency("EUR");
        mvc.perform(get("/v1/offers/of_4")).andExpect(jsonPath("$.price_lei").isEmpty());
    }
    @Test void legacyApiAndV1Coexist() throws Exception {
        com.foodfinder.publicapi.PublicApiService legacy=mock(com.foodfinder.publicapi.PublicApiService.class);
        when(legacy.listRestaurants(null,null,null,0,20)).thenReturn(List.of());
        MockMvc both=MockMvcBuilders.standaloneSetup(new CatalogController(restaurants,menus,items,products,evidence,geography),
            new com.foodfinder.publicapi.PublicController(legacy)).build();
        both.perform(get("/api/restaurants")).andExpect(status().isOk()).andExpect(content().json("[]"));
        both.perform(get("/v1/restaurants/demo")).andExpect(status().isOk());
        verify(legacy).listRestaurants(null,null,null,0,20);
    }
    @Test void exportActualResponsesForSchemaValidation() throws Exception {
        java.nio.file.Path directory=java.nio.file.Path.of("target/catalog-contract");
        java.nio.file.Files.createDirectories(directory);
        String[] paths={"/v1/neighborhoods","/v1/restaurants/demo","/v1/locations/loc_demo/menu","/v1/offers/of_4"};
        for(int i=0;i<paths.length;i++) {
            String json=mvc.perform(get(paths[i])).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            java.nio.file.Files.writeString(directory.resolve(i+".json"),json);
        }
    }
}
