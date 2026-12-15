package com.foodfinder.publicapi;

import com.foodfinder.IntegrationTest;
import com.foodfinder.csv.IngredientsCsv;
import com.foodfinder.csv.MenuCsv;
import com.foodfinder.csv.MenuItemCsv;
import com.foodfinder.csv.ProductCsv;
import com.foodfinder.csv.RestaurantCsv;
import com.foodfinder.photo.Photo;
import com.foodfinder.photo.PhotoRepository;
import com.foodfinder.photo.PhotoSourceType;
import com.foodfinder.photo.PhotoStatus;
import com.foodfinder.product.Product;
import com.foodfinder.product.ProductRepository;
import com.foodfinder.restaurant.Restaurant;
import com.foodfinder.restaurant.RestaurantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.io.StringReader;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@IntegrationTest
@AutoConfigureMockMvc
@Transactional
class PublicSharePageTest {

    @Autowired MockMvc mvc;
    @Autowired RestaurantCsv restaurantCsv;
    @Autowired ProductCsv productCsv;
    @Autowired MenuCsv menuCsv;
    @Autowired MenuItemCsv menuItemCsv;
    @Autowired IngredientsCsv ingredientsCsv;
    @Autowired RestaurantRepository restaurantRepository;
    @Autowired ProductRepository productRepository;
    @Autowired PhotoRepository photoRepository;

    @BeforeEach
    void seed() throws Exception {
        restaurantCsv.parse(new StringReader("""
                restaurant_key,name,address_line,city,latitude,longitude,status
                share-roata,Roata Test,Str. Alexandru Ciura 6,Cluj-Napoca,46.7712,23.5861,ACTIVE
                """), false);
        productCsv.parse(new StringReader("""
                product_key,restaurant_key,name,description,weight_grams,status
                share-sarmale,share-roata,Sarmale cu mămăligă,Sarmale tradiționale cu smântână și ardei iute,420,ACTIVE
                share-ciorba,share-roata,Ciorbă de legume,Ciorbă de casă cu verdeață,350,ACTIVE
                """), false);
        menuCsv.parse(new StringReader("menu_key,restaurant_key,name,status\nshare-main,share-roata,Meniu Principal,PUBLISHED\n"), false);
        menuItemCsv.parse(new StringReader("""
                menu_key,product_key,section_name,price,currency,available
                share-main,share-sarmale,Feluri principale,48.00,RON,true
                share-main,share-ciorba,Supe și ciorbe,24.50,RON,true
                """), false);
        ingredientsCsv.parse(new StringReader("""
                product_key,position,name,is_allergen,allergen_code,percentage,origin_country
                share-sarmale,1,Carne de porc,false,,,RO
                share-sarmale,2,Smântână,true,milk,,RO
                """), false);

        Restaurant r = restaurantRepository.findByRestaurantKey("share-roata").orElseThrow();
        Product p = productRepository.findByProductKey("share-sarmale").orElseThrow();
        Photo photo = new Photo();
        photo.setPhotoKey("share-sarmale-photo");
        photo.setRestaurantId(r.getId());
        photo.setProductId(p.getId());
        photo.setSourceType(PhotoSourceType.IMPORTED_URL);
        photo.setExternalUrl("https://example.com/sarmale.jpg");
        photo.setPrimaryPhoto(false);
        photo.setStatus(PhotoStatus.ACTIVE);
        photoRepository.save(photo);

        Photo userPhoto = new Photo();
        userPhoto.setPhotoKey("share-sarmale-real");
        userPhoto.setRestaurantId(r.getId());
        userPhoto.setProductId(p.getId());
        userPhoto.setSourceType(PhotoSourceType.USER_CONTRIBUTED);
        userPhoto.setExternalUrl("https://example.com/sarmale-real.jpg");
        userPhoto.setPrimaryPhoto(false);
        userPhoto.setStatus(PhotoStatus.ACTIVE);
        photoRepository.save(userPhoto);
    }

    @Test
    void publicCatalogIndexRendersRestaurantsAndRestaurantSummaryExposesPreviews() throws Exception {
        mvc.perform(get("/r"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ff-site-header")))
                .andExpect(content().string(containsString("ff-site-footer")))
                .andExpect(content().string(containsString("Roata Test")))
                .andExpect(content().string(containsString("Str. Alexandru Ciura 6")))
                .andExpect(content().string(containsString("/api/photos/share-sarmale-photo/thumbnail")))
                .andExpect(content().string(containsString("2 preparate")));

        mvc.perform(get("/api/restaurants").param("q", "roata"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").value("share-roata"))
                .andExpect(jsonPath("$[0].addressLine").value("Str. Alexandru Ciura 6"))
                .andExpect(jsonPath("$[0].previewThumbnailUrl").value("/api/photos/share-sarmale-photo/thumbnail"))
                .andExpect(jsonPath("$[0].productCount").value(2));

        mvc.perform(get("/api/menus/share-main"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sections[0].items[0].image.sourceType").value("IMPORTED_URL"))
                .andExpect(jsonPath("$.sections[0].items[0].photos.length()").value(2))
                .andExpect(jsonPath("$.sections[0].items[0].photos[0].sourceType").value("IMPORTED_URL"))
                .andExpect(jsonPath("$.sections[0].items[0].photos[1].sourceType").value("USER_CONTRIBUTED"));
    }

    @Test
    void dishSharePageRendersOpenGraphMetadataAndDetails() throws Exception {
        mvc.perform(get("/p/share-sarmale"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ff-site-header")))
                .andExpect(content().string(containsString("aria-label=\"Breadcrumb\"")))
                .andExpect(content().string(containsString("/grup/nou?local=share-roata")))
                .andExpect(content().string(containsString("property=\"og:title\" content=\"Sarmale cu mămăligă · 48 lei @ Roata Test\"")))
                .andExpect(content().string(containsString("property=\"og:image\" content=\"https://food.treloc.com/api/photos/share-sarmale-photo/content\"")))
                .andExpect(content().string(containsString("property=\"og:url\" content=\"https://food.treloc.com/p/share-sarmale\"")))
                .andExpect(content().string(containsString("foodfinder://p/share-sarmale")))
                .andExpect(content().string(containsString("420 g")))
                .andExpect(content().string(containsString("Alergen: milk")));
    }

    @Test
    void restaurantSharePageRendersMenuAndDishHighlight() throws Exception {
        mvc.perform(get("/r/share-roata"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ff-site-header")))
                .andExpect(content().string(containsString("aria-label=\"Breadcrumb\"")))
                .andExpect(content().string(containsString("id=\"menu-search\"")))
                .andExpect(content().string(containsString("/grup/nou?local=share-roata")))
                .andExpect(content().string(containsString("Roata Test")))
                .andExpect(content().string(containsString("Feluri principale")))
                .andExpect(content().string(containsString("48 lei")))
                .andExpect(content().string(containsString("24,50 lei")))
                .andExpect(content().string(containsString("foodfinder://r/share-roata")));

        mvc.perform(get("/r/share-roata").param("dish", "share-sarmale"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Preparat trimis")))
                .andExpect(content().string(containsString("property=\"og:title\" content=\"Sarmale cu mămăligă · 48 lei @ Roata Test\"")))
                .andExpect(content().string(containsString("property=\"og:image\" content=\"https://food.treloc.com/api/photos/share-sarmale-photo/content\"")))
                .andExpect(content().string(containsString("foodfinder://r/share-roata?dish=share-sarmale")));
    }

    @Test
    void missingDishOrRestaurantReturns404Html() throws Exception {
        mvc.perform(get("/p/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(containsString("ff-site-header")))
                .andExpect(content().string(containsString("href=\"/pranz\"")))
                .andExpect(content().string(containsString("href=\"/r\"")))
                .andExpect(content().string(containsString("Preparatul nu a fost găsit")));

        mvc.perform(get("/r/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(containsString("ff-site-header")))
                .andExpect(content().string(containsString("Restaurantul nu a fost găsit")));
    }

    @Test
    void restaurantSharePagePlacesFoodSectionsBeforeDrinkSections() throws Exception {
        restaurantCsv.parse(new StringReader("""
                restaurant_key,name,address_line,city,latitude,longitude,status
                share-bar-first,Casa Test,Str. Memorandumului 1,Cluj-Napoca,46.7700,23.5890,ACTIVE
                """), false);
        productCsv.parse(new StringReader("""
                product_key,restaurant_key,name,description,weight_grams,status
                share-tuica,share-bar-first,Țuică de prune,Băutură tradițională,50,ACTIVE
                share-papricas,share-bar-first,Papricaș de pui,Cu găluște de casă,380,ACTIVE
                """), false);
        menuCsv.parse(new StringReader("menu_key,restaurant_key,name,status\nshare-bar-menu,share-bar-first,Meniu,PUBLISHED\n"), false);
        menuItemCsv.parse(new StringReader("""
                menu_key,product_key,section_name,price,currency,available
                share-bar-menu,share-tuica,Băuturi spirtoase,18.00,RON,true
                share-bar-menu,share-papricas,Feluri principale,42.00,RON,true
                """), false);

        String html = mvc.perform(get("/r/share-bar-first"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        int foodIdx = html.indexOf("id=\"sec-feluri-principale\"");
        int drinkIdx = html.indexOf("id=\"sec-bauturi-spirtoase\"");
        org.assertj.core.api.Assertions.assertThat(foodIdx).isGreaterThan(0);
        org.assertj.core.api.Assertions.assertThat(drinkIdx).isGreaterThan(foodIdx);
    }

    @Test
    void productSummaryExposesFullImageUrlAlongsideThumbnail() throws Exception {
        mvc.perform(get("/api/products").param("restaurant", "share-roata").param("hasPhoto", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").value("share-sarmale"))
                .andExpect(jsonPath("$[0].thumbnailUrl").value("/api/photos/share-sarmale-photo/thumbnail"))
                .andExpect(jsonPath("$[0].imageUrl").value("/api/photos/share-sarmale-photo/content"));
    }

    @Test
    void androidAppLinksWellKnownEndpointIsPublicAndValid() throws Exception {
        mvc.perform(get("/.well-known/assetlinks.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].relation[0]").value("delegate_permission/common.handle_all_urls"))
                .andExpect(jsonPath("$[0].target.namespace").value("android_app"))
                .andExpect(jsonPath("$[0].target.package_name").value("com.treloc.food"))
                .andExpect(jsonPath("$[0].target.sha256_cert_fingerprints[0]").isNotEmpty());
    }
}
