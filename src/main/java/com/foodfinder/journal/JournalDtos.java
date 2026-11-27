package com.foodfinder.journal;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

public final class JournalDtos {
    private JournalDtos() { }
    public static final String KEY = "^[a-z0-9]+(?:-[a-z0-9]+)*$";
    public record Location(String id, String restaurantId, String name, String address,
                           BigDecimal latitude, BigDecimal longitude) { }
    public record Dish(String id, String locationId, String name, String description,
                       String price, String currency, boolean available, String offerVersionId) { }
    public record Capabilities(int contractVersion, boolean contributionsEnabled) { }
    public record Submit(
            @NotNull UUID id,
            @NotBlank @Pattern(regexp=KEY) @Size(max=120) String locationId,
            @Pattern(regexp=KEY) @Size(max=160) String dishId,
            @NotNull @Size(max=200) String declaredDishName,
            @NotNull LocalDate visitedOn,
            @NotBlank @Size(max=6990508) String imageBase64,
            @NotNull @AssertTrue Boolean consent) {
        @JsonAnySetter public void rejectUnknown(String key, Object ignored) {
            throw new JournalException(400, "Unsupported contribution field");
        }
    }
    public record Review(
            @NotNull @Pattern(regexp="approve|reject") String decision,
            @Pattern(regexp=KEY) @Size(max=160) String dishId,
            @Size(max=1000) String reason,
            @NotNull @Min(0) Long expectedRevision) { }
    public record Contribution(UUID id, String status, String locationId, String dishId,
            String dishName, String declaredDishName, LocalDate visitedOn,
            String reviewNote, String imageUrl, String verification) { }
    public record AdminContribution(UUID id, String status, String locationId, String locationName,
            String dishId, String dishName, String declaredDishName, LocalDate visitedOn,
            String reviewNote, String imageUrl, String claimedDishId, String claimedDishName,
            OffsetDateTime createdAt, String reviewer, String verification, long revision) { }
    public record Submitted(Contribution contribution, boolean created) { }
}
