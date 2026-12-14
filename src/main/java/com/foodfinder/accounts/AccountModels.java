package com.foodfinder.accounts;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

public final class AccountModels {

    private AccountModels() {}

    public record AuthenticatedUser(
            UUID userId,
            UUID sessionId,
            String email,
            String displayName) {}

    public record UserProfileDto(
            UUID id,
            String email,
            String displayName,
            Instant createdAt,
            long syncRevision,
            Instant lastSyncAt) {}

    public record AuthResponse(
            String token,
            Instant expiresAt,
            UserProfileDto user) {}

    public record RegisterRequest(
            String email,
            String password,
            String displayName,
            String deviceLabel) {}

    public record LoginRequest(
            String email,
            String password,
            String deviceLabel) {}

    public record UpdateProfileRequest(
            String displayName,
            String currentPassword,
            String newPassword) {}

    public record DeleteAccountRequest(
            String password) {}

    public record SyncSnapshotDto(
            long revision,
            Instant updatedAt,
            JsonNode tasteProfile,
            long tasteProfileUpdatedAt,
            JsonNode dishStates,
            JsonNode entries,
            JsonNode deletedEntries) {}

    public record SyncPutRequest(
            long baseRevision,
            JsonNode tasteProfile,
            Long tasteProfileUpdatedAt,
            JsonNode dishStates,
            JsonNode entries,
            JsonNode deletedEntries) {}

    public record SyncConflictResponse(
            String code,
            String message,
            SyncSnapshotDto serverSnapshot) {}

    public record ErrorResponse(
            String code,
            String message) {}

    public record SessionInfoDto(
            UUID id,
            String deviceLabel,
            Instant createdAt,
            Instant lastUsedAt,
            Instant expiresAt,
            boolean current) {}

    public record TasteHintsDto(
            String diet,
            String dietLabel,
            Integer maxBudgetLei,
            java.util.List<String> strictAllergens,
            java.util.List<String> likes,
            boolean empty,
            String summary) {}
}
