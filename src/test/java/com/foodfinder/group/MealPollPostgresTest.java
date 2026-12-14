package com.foodfinder.group;

import com.foodfinder.IntegrationTest;
import com.foodfinder.admin.DailyMenuAdminService;
import com.foodfinder.menu.MenuFreshness;
import com.foodfinder.menu.MenuType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@IntegrationTest
@Transactional
class MealPollPostgresTest {
    @Autowired DailyMenuAdminService menus;
    @Autowired LunchOptions options;
    @Autowired MealPollService polls;

    @Test
    void publishedMenuCanBeProposedAndConfirmedWithTheMigratedSchema() {
        var day = polls.today().plusDays(1);
        String key = "test-grup";
        menus.upsert(new DailyMenuAdminService.DailyMenuUpsertRequest(
                new DailyMenuAdminService.RestaurantUpsert(
                        key, "Bistro Test", "Str. Test 1", "Cluj-Napoca", null, null, null),
                "test-grup-" + day, "Prânz", MenuType.DAILY, MenuFreshness.VERIFIED_TODAY,
                "12:00–15:00", null, day, day, null, true,
                List.of(new DailyMenuAdminService.DailyItemUpsert(
                        null, "Tocăniță", "Fel principal", null, new BigDecimal("37.50"),
                        "RON", "350 g", 350, "Fel principal", null, true, 0, List.of()))
        ), "test-admin");

        var offer = options.on(day).stream().filter(o -> o.restaurantKey().equals(key)).findFirst().orElseThrow();
        var id = polls.create(new MealPollService.NewPoll(day, LocalTime.of(12, 15), "Sora",
                2, List.of(offer.id())), "host");
        polls.vote(id, "host", new MealPollService.Ballot("Vlad", false, List.of(key)));
        var voted = polls.vote(id, "guest", new MealPollService.Ballot("Ana", false, List.of(key)));
        polls.decide(id, "host", new MealPollService.Decision(voted.revision(), key));

        var result = polls.read(id, "guest");
        assertThat(result.winner()).isEqualTo(key);
        assertThat(result.places().getFirst().meal()).isEqualTo("Tocăniță");
        assertThat(result.places().getFirst().priceLabel()).isEqualTo(offer.priceLabel());
        assertThat(result.departure()).isEqualTo(LocalTime.of(12, 15));
        assertThat(result.date()).isEqualTo(day);
        assertThat(result.counts()).containsEntry(key, 2);
        assertThat(result.organizer()).isFalse();
    }
}
