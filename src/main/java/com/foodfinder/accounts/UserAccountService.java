package com.foodfinder.accounts;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class UserAccountService {

    private static final Duration SESSION_TTL = Duration.ofDays(90);
    private static final Duration SLIDING_REFRESH_THRESHOLD = Duration.ofDays(80);
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_PASSWORD_LENGTH = 128;
    private static final int MAX_DISPLAY_NAME_LENGTH = 80;
    private static final int MAX_SYNC_PAYLOAD_BYTES = 2 * 1024 * 1024;
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]{2,}$");

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();
    private final String dummyPasswordHash;

    public UserAccountService(
            JdbcTemplate jdbc,
            PasswordEncoder passwordEncoder,
            ObjectMapper mapper,
            Clock clock) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.mapper = mapper;
        this.clock = clock;
        this.dummyPasswordHash = passwordEncoder.encode("foodfinder-constant-time-guard-not-usable");
    }

    public static final class AccountException extends RuntimeException {
        private final HttpStatus status;
        private final String code;

        public AccountException(HttpStatus status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public HttpStatus status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    public static final class SyncConflictException extends RuntimeException {
        private final AccountModels.SyncSnapshotDto serverSnapshot;

        public SyncConflictException(AccountModels.SyncSnapshotDto serverSnapshot) {
            super("Există modificări mai noi în cloud. Se reîncearcă fuziunea.");
            this.serverSnapshot = serverSnapshot;
        }

        public AccountModels.SyncSnapshotDto serverSnapshot() {
            return serverSnapshot;
        }
    }

    @Transactional
    public AccountModels.AuthResponse register(AccountModels.RegisterRequest req) {
        String email = normalizeAndValidateEmail(req == null ? null : req.email());
        String password = validatePassword(req == null ? null : req.password());
        String displayName = normalizeDisplayName(req == null ? null : req.displayName(), email);
        String deviceLabel = cleanDeviceLabel(req == null ? null : req.deviceLabel());

        Instant now = clock.instant();
        UUID userId = UUID.randomUUID();
        String hash = passwordEncoder.encode(password);

        int inserted = jdbc.update("""
                INSERT INTO app_user (id, email, display_name, password_hash, created_at, updated_at, last_login_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (email) DO NOTHING
                """, userId, email, displayName, hash, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
        if (inserted == 0) {
            throw new AccountException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "Există deja un cont cu această adresă de email.");
        }

        jdbc.update("""
                INSERT INTO user_sync_snapshot (
                    user_id, revision, taste_profile_json, taste_profile_updated_at,
                    dish_states_json, entries_json, deleted_entries_json, updated_at
                ) VALUES (?, 1, '{}'::jsonb, 0, '{}'::jsonb, '[]'::jsonb, '{}'::jsonb, ?)
                """, userId, Timestamp.from(now));

        IssuedSession session = issueSession(userId, deviceLabel, now);
        AccountModels.UserProfileDto profile = new AccountModels.UserProfileDto(
                userId, email, displayName, now, 1L, now);
        return new AccountModels.AuthResponse(session.rawToken(), session.expiresAt(), profile);
    }

    @Transactional
    public AccountModels.AuthResponse login(AccountModels.LoginRequest req) {
        String email = normalizeEmailOrEmpty(req == null ? null : req.email());
        String password = req == null || req.password() == null ? "" : req.password();
        String deviceLabel = cleanDeviceLabel(req == null ? null : req.deviceLabel());

        if (email.isEmpty() || password.isEmpty() || password.length() > MAX_PASSWORD_LENGTH) {
            passwordEncoder.matches(password.length() > MAX_PASSWORD_LENGTH ? "invalid" : password, dummyPasswordHash);
            throw invalidCredentials();
        }

        List<UserRow> rows = jdbc.query("""
                SELECT id, email, display_name, password_hash, created_at
                FROM app_user
                WHERE email = ?
                """, (rs, n) -> new UserRow(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getTimestamp(5).toInstant()
        ), email);

        if (rows.isEmpty()) {
            // Constant-time guard against email enumeration
            passwordEncoder.matches(password, dummyPasswordHash);
            throw invalidCredentials();
        }

        UserRow user = rows.getFirst();
        if (!passwordEncoder.matches(password, user.passwordHash())) {
            throw invalidCredentials();
        }

        Instant now = clock.instant();
        jdbc.update("UPDATE app_user SET last_login_at = ?, updated_at = ? WHERE id = ?",
                Timestamp.from(now), Timestamp.from(now), user.id());
        IssuedSession session = issueSession(user.id(), deviceLabel, now);
        return new AccountModels.AuthResponse(session.rawToken(), session.expiresAt(), loadProfile(user.id()));
    }

    public Optional<AccountModels.AuthenticatedUser> authenticate(String rawToken) {
        if (rawToken == null || rawToken.length() < 24 || rawToken.length() > 128) {
            return Optional.empty();
        }
        String hash = sha256Hex(rawToken);
        Instant now = clock.instant();
        List<SessionAuthRow> rows = jdbc.query("""
                SELECT s.id, u.id, u.email, u.display_name, s.expires_at, s.last_used_at
                FROM user_session s
                JOIN app_user u ON u.id = s.user_id
                WHERE s.token_hash = ?
                  AND s.revoked_at IS NULL
                  AND s.expires_at > ?
                """, (rs, n) -> new SessionAuthRow(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getString(4),
                rs.getTimestamp(5).toInstant(),
                rs.getTimestamp(6).toInstant()
        ), hash, Timestamp.from(now));

        if (rows.isEmpty()) {
            return Optional.empty();
        }
        SessionAuthRow row = rows.getFirst();
        // Sliding renewal when less than 80 days remain on a 90-day session,
        // and touch last_used_at at most every 5 minutes for accurate device activity.
        if (Duration.between(now, row.expiresAt()).compareTo(SLIDING_REFRESH_THRESHOLD) < 0) {
            jdbc.update("UPDATE user_session SET last_used_at = ?, expires_at = ? WHERE id = ?",
                    Timestamp.from(now), Timestamp.from(now.plus(SESSION_TTL)), row.sessionId());
        } else if (Duration.between(row.lastUsedAt(), now).compareTo(Duration.ofMinutes(5)) >= 0) {
            jdbc.update("UPDATE user_session SET last_used_at = ? WHERE id = ?",
                    Timestamp.from(now), row.sessionId());
        }
        return Optional.of(new AccountModels.AuthenticatedUser(
                row.userId(), row.sessionId(), row.email(), row.displayName()));
    }

    @Transactional
    public void logout(UUID sessionId) {
        jdbc.update("UPDATE user_session SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL",
                Timestamp.from(clock.instant()), sessionId);
    }

    @Transactional
    public void logoutAll(UUID userId, UUID keepSessionId) {
        if (keepSessionId == null) {
            jdbc.update("UPDATE user_session SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL",
                    Timestamp.from(clock.instant()), userId);
        } else {
            jdbc.update("UPDATE user_session SET revoked_at = ? WHERE user_id = ? AND id <> ? AND revoked_at IS NULL",
                    Timestamp.from(clock.instant()), userId, keepSessionId);
        }
    }

    public List<AccountModels.SessionInfoDto> listActiveSessions(UUID userId, UUID currentSessionId) {
        Instant now = clock.instant();
        List<AccountModels.SessionInfoDto> rows = jdbc.query("""
                SELECT id, device_label, created_at, last_used_at, expires_at
                FROM user_session
                WHERE user_id = ?
                  AND revoked_at IS NULL
                  AND expires_at > ?
                ORDER BY last_used_at DESC, created_at DESC
                """, (rs, n) -> {
            UUID sid = rs.getObject(1, UUID.class);
            String label = rs.getString(2);
            return new AccountModels.SessionInfoDto(
                    sid,
                    (label == null || label.isBlank()) ? "Dispozitiv necunoscut" : label,
                    rs.getTimestamp(3).toInstant(),
                    rs.getTimestamp(4).toInstant(),
                    rs.getTimestamp(5).toInstant(),
                    sid.equals(currentSessionId)
            );
        }, userId, Timestamp.from(now));
        return rows.stream()
                .sorted(java.util.Comparator.comparing((AccountModels.SessionInfoDto s) -> s.current() ? 0 : 1)
                        .thenComparing(AccountModels.SessionInfoDto::lastUsedAt, java.util.Comparator.reverseOrder()))
                .toList();
    }

    @Transactional
    public void revokeSession(UUID userId, UUID targetSessionId) {
        int updated = jdbc.update("""
                UPDATE user_session
                SET revoked_at = ?
                WHERE id = ? AND user_id = ? AND revoked_at IS NULL
                """, Timestamp.from(clock.instant()), targetSessionId, userId);
        if (updated == 0) {
            throw new AccountException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Sesiunea nu a fost găsită.");
        }
    }

    public AccountModels.TasteHintsDto loadTasteHints(UUID userId) {
        List<String> rows = jdbc.query(
                "SELECT taste_profile_json::text FROM user_sync_snapshot WHERE user_id = ?",
                (rs, n) -> rs.getString(1),
                userId);
        if (rows.isEmpty() || rows.getFirst() == null || rows.getFirst().isBlank()) {
            return new AccountModels.TasteHintsDto("none", null, null, List.of(), List.of(), true, null);
        }
        try {
            JsonNode node = mapper.readTree(rows.getFirst());
            if (node == null || !node.isObject()) {
                return new AccountModels.TasteHintsDto("none", null, null, List.of(), List.of(), true, null);
            }
            String diet = textField(node, "diet", "none").toLowerCase(Locale.ROOT);
            String dietLabel = switch (diet) {
                case "vegan" -> "Vegan / De post";
                case "vegetarian" -> "Vegetarian";
                case "pescatarian" -> "Pescatarian";
                case "no_red_meat" -> "Fără carne roșie";
                default -> null;
            };
            Integer maxBudget = null;
            JsonNode budgetNode = node.get("maxBudgetLei");
            if (budgetNode != null && budgetNode.isNumber()) {
                int v = budgetNode.asInt();
                if (v >= 10 && v <= 500) maxBudget = v;
            }
            List<String> allergens = stringListField(node, "strictAllergens", 12);
            List<String> likes = stringListField(node, "likes", 8);
            boolean empty = dietLabel == null && maxBudget == null && allergens.isEmpty() && likes.isEmpty();
            java.util.List<String> parts = new java.util.ArrayList<>();
            if (dietLabel != null) parts.add(dietLabel);
            if (maxBudget != null) parts.add("Max. " + maxBudget + " lei");
            if (!likes.isEmpty()) parts.add("Îți plac: " + String.join(", ", likes.stream().limit(3).toList()));
            String summary = parts.isEmpty() ? null : String.join(" · ", parts);
            return new AccountModels.TasteHintsDto(diet, dietLabel, maxBudget, allergens, likes, empty, summary);
        } catch (Exception ex) {
            return new AccountModels.TasteHintsDto("none", null, null, List.of(), List.of(), true, null);
        }
    }

    private static String textField(JsonNode node, String key, String fallback) {
        JsonNode v = node.get(key);
        if (v == null || v.isNull() || !v.isString()) return fallback;
        String s = v.asString("").trim();
        return s.isEmpty() ? fallback : s;
    }

    private static List<String> stringListField(JsonNode node, String key, int maxItems) {
        JsonNode arr = node.get(key);
        if (arr == null || !arr.isArray()) return List.of();
        java.util.List<String> out = new java.util.ArrayList<>();
        for (JsonNode item : arr) {
            if (item != null && item.isString()) {
                String s = item.asString("").trim();
                if (!s.isEmpty() && s.length() <= 40) {
                    out.add(s);
                    if (out.size() >= maxItems) break;
                }
            }
        }
        return List.copyOf(out);
    }

    public AccountModels.UserProfileDto loadProfile(UUID userId) {
        List<AccountModels.UserProfileDto> rows = jdbc.query("""
                SELECT u.id, u.email, u.display_name, u.created_at,
                       COALESCE(s.revision, 1), COALESCE(s.updated_at, u.created_at)
                FROM app_user u
                LEFT JOIN user_sync_snapshot s ON s.user_id = u.id
                WHERE u.id = ?
                """, (rs, n) -> new AccountModels.UserProfileDto(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getTimestamp(4).toInstant(),
                rs.getLong(5),
                rs.getTimestamp(6).toInstant()
        ), userId);
        if (rows.isEmpty()) {
            throw new AccountException(HttpStatus.UNAUTHORIZED, "SESSION_INVALID", "Sesiunea nu mai este validă.");
        }
        return rows.getFirst();
    }

    @Transactional
    public AccountModels.UserProfileDto updateProfile(AccountModels.AuthenticatedUser auth, AccountModels.UpdateProfileRequest req) {
        if (req == null) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Lipsesc datele de actualizare.");
        }
        boolean hasName = req.displayName() != null && !req.displayName().isBlank();
        boolean hasNewPassword = req.newPassword() != null && !req.newPassword().isEmpty();
        if (!hasName && !hasNewPassword) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "EMPTY_UPDATE", "Nu a fost trimis niciun câmp de modificat.");
        }

        Instant now = clock.instant();
        if (hasName) {
            String cleanName = req.displayName().trim();
            if (cleanName.length() < 2 || cleanName.length() > MAX_DISPLAY_NAME_LENGTH) {
                throw new AccountException(HttpStatus.BAD_REQUEST, "INVALID_NAME",
                        "Numele afișat trebuie să aibă între 2 și 80 de caractere.");
            }
            jdbc.update("UPDATE app_user SET display_name = ?, updated_at = ? WHERE id = ?",
                    cleanName, Timestamp.from(now), auth.userId());
        }

        if (hasNewPassword) {
            String currentPass = req.currentPassword() == null ? "" : req.currentPassword();
            String currentHash = jdbc.queryForObject(
                    "SELECT password_hash FROM app_user WHERE id = ?", String.class, auth.userId());
            if (currentHash == null || !passwordEncoder.matches(currentPass, currentHash)) {
                throw new AccountException(HttpStatus.UNAUTHORIZED, "INVALID_PASSWORD", "Parola actuală este incorectă.");
            }
            String validNew = validatePassword(req.newPassword());
            String newHash = passwordEncoder.encode(validNew);
            jdbc.update("UPDATE app_user SET password_hash = ?, updated_at = ? WHERE id = ?",
                    newHash, Timestamp.from(now), auth.userId());
            // Revoke all other devices on password change
            logoutAll(auth.userId(), auth.sessionId());
        }

        return loadProfile(auth.userId());
    }

    @Transactional
    public void deleteAccount(UUID userId, String password) {
        if (password == null || password.isEmpty() || password.length() > MAX_PASSWORD_LENGTH) {
            throw new AccountException(HttpStatus.UNAUTHORIZED, "INVALID_PASSWORD", "Introdu parola pentru a confirma ștergerea contului.");
        }
        List<String> hashes = jdbc.query(
                "SELECT password_hash FROM app_user WHERE id = ?",
                (rs, n) -> rs.getString(1), userId);
        if (hashes.isEmpty() || !passwordEncoder.matches(password, hashes.getFirst())) {
            throw new AccountException(HttpStatus.UNAUTHORIZED, "INVALID_PASSWORD", "Parola este incorectă.");
        }
        jdbc.update("DELETE FROM app_user WHERE id = ?", userId);
    }

    @Transactional
    public void deleteAccountByCredentials(String rawEmail, String password) {
        String email = normalizeEmailOrEmpty(rawEmail);
        if (email.isEmpty() || password == null || password.isEmpty() || password.length() > MAX_PASSWORD_LENGTH) {
            passwordEncoder.matches("invalid", dummyPasswordHash);
            throw invalidCredentials();
        }
        List<UserRow> rows = jdbc.query("""
                SELECT id, email, display_name, password_hash, created_at
                FROM app_user WHERE email = ?
                """, (rs, n) -> new UserRow(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getTimestamp(5).toInstant()
        ), email);
        if (rows.isEmpty()) {
            passwordEncoder.matches(password, dummyPasswordHash);
            throw invalidCredentials();
        }
        UserRow user = rows.getFirst();
        if (!passwordEncoder.matches(password, user.passwordHash())) {
            throw invalidCredentials();
        }
        jdbc.update("DELETE FROM app_user WHERE id = ?", user.id());
    }

    public AccountModels.SyncSnapshotDto getSyncSnapshot(UUID userId) {
        List<AccountModels.SyncSnapshotDto> rows = jdbc.query("""
                SELECT revision, updated_at, taste_profile_json::text, taste_profile_updated_at,
                       dish_states_json::text, entries_json::text, deleted_entries_json::text
                FROM user_sync_snapshot
                WHERE user_id = ?
                """, (rs, n) -> new AccountModels.SyncSnapshotDto(
                rs.getLong(1),
                rs.getTimestamp(2).toInstant(),
                parseJson(rs.getString(3), "{}"),
                rs.getLong(4),
                parseJson(rs.getString(5), "{}"),
                parseJson(rs.getString(6), "[]"),
                parseJson(rs.getString(7), "{}")
        ), userId);
        if (!rows.isEmpty()) {
            return rows.getFirst();
        }
        Instant now = clock.instant();
        return new AccountModels.SyncSnapshotDto(
                1L, now, parseJson("{}", "{}"), 0L, parseJson("{}", "{}"), parseJson("[]", "[]"), parseJson("{}", "{}"));
    }

    @Transactional
    public AccountModels.SyncSnapshotDto putSyncSnapshot(UUID userId, AccountModels.SyncPutRequest req) {
        if (req == null || req.baseRevision() < 1) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "INVALID_REVISION", "Revizia de bază nu este validă.");
        }
        String tasteJson = writeJsonValidated(req.tasteProfile(), "{}", true);
        String dishStatesJson = writeJsonValidated(req.dishStates(), "{}", true);
        String entriesJson = writeJsonValidated(req.entries(), "[]", false);
        String deletedJson = writeJsonValidated(req.deletedEntries(), "{}", true);
        long tasteUpdatedAt = req.tasteProfileUpdatedAt() == null ? 0L : Math.max(0L, req.tasteProfileUpdatedAt());

        int totalBytes = tasteJson.getBytes(StandardCharsets.UTF_8).length
                + dishStatesJson.getBytes(StandardCharsets.UTF_8).length
                + entriesJson.getBytes(StandardCharsets.UTF_8).length
                + deletedJson.getBytes(StandardCharsets.UTF_8).length;
        if (totalBytes > MAX_SYNC_PAYLOAD_BYTES) {
            throw new AccountException(HttpStatus.PAYLOAD_TOO_LARGE, "SYNC_TOO_LARGE",
                    "Datele de sincronizat depășesc limita maximă (2 MB).");
        }

        Instant now = clock.instant();
        // Ensure row exists even for migrated/edge cases
        jdbc.update("""
                INSERT INTO user_sync_snapshot (
                    user_id, revision, taste_profile_json, taste_profile_updated_at,
                    dish_states_json, entries_json, deleted_entries_json, updated_at
                ) VALUES (?, 1, '{}'::jsonb, 0, '{}'::jsonb, '[]'::jsonb, '{}'::jsonb, ?)
                ON CONFLICT (user_id) DO NOTHING
                """, userId, Timestamp.from(now));

        int updated = jdbc.update("""
                UPDATE user_sync_snapshot
                SET revision = revision + 1,
                    taste_profile_json = ?::jsonb,
                    taste_profile_updated_at = ?,
                    dish_states_json = ?::jsonb,
                    entries_json = ?::jsonb,
                    deleted_entries_json = ?::jsonb,
                    updated_at = ?
                WHERE user_id = ? AND revision = ?
                """,
                tasteJson, tasteUpdatedAt, dishStatesJson, entriesJson, deletedJson,
                Timestamp.from(now), userId, req.baseRevision());

        if (updated == 0) {
            throw new SyncConflictException(getSyncSnapshot(userId));
        }
        return getSyncSnapshot(userId);
    }

    private IssuedSession issueSession(UUID userId, String deviceLabel, Instant now) {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String hash = sha256Hex(rawToken);
        Instant expiresAt = now.plus(SESSION_TTL);
        jdbc.update("""
                INSERT INTO user_session (id, user_id, token_hash, device_label, created_at, last_used_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), userId, hash, deviceLabel,
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(expiresAt));
        return new IssuedSession(rawToken, expiresAt);
    }

    private JsonNode parseJson(String raw, String fallback) {
        try {
            return mapper.readTree(raw == null || raw.isBlank() ? fallback : raw);
        } catch (Exception ex) {
            return mapper.readTree(fallback);
        }
    }

    private String writeJsonValidated(JsonNode node, String defaultRaw, boolean expectObject) {
        if (node == null || node.isNull()) {
            return defaultRaw;
        }
        if (expectObject && !node.isObject()) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "INVALID_SYNC_SHAPE", "Format JSON invalid pentru sincronizare.");
        }
        if (!expectObject && !node.isArray()) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "INVALID_SYNC_SHAPE", "Lista de însemnări trebuie să fie un array JSON.");
        }
        return mapper.writeValueAsString(node);
    }

    private static String normalizeEmailOrEmpty(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeAndValidateEmail(String raw) {
        String email = normalizeEmailOrEmpty(raw);
        if (email.isEmpty() || email.length() > 254 || !EMAIL_PATTERN.matcher(email).matches()) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "INVALID_EMAIL", "Introdu o adresă de email validă.");
        }
        return email;
    }

    private static String validatePassword(String raw) {
        if (raw == null || raw.length() < MIN_PASSWORD_LENGTH) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "WEAK_PASSWORD",
                    "Parola trebuie să aibă cel puțin 8 caractere.");
        }
        if (raw.length() > MAX_PASSWORD_LENGTH) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "PASSWORD_TOO_LONG",
                    "Parola este prea lungă (maxim 128 caractere).");
        }
        return raw;
    }

    private static String normalizeDisplayName(String raw, String email) {
        String clean = raw == null ? "" : raw.trim();
        if (clean.isEmpty()) {
            String localPart = email.contains("@") ? email.substring(0, email.indexOf('@')) : "Utilizator";
            clean = localPart.length() >= 2 ? localPart : "Utilizator";
        }
        if (clean.length() < 2 || clean.length() > MAX_DISPLAY_NAME_LENGTH) {
            throw new AccountException(HttpStatus.BAD_REQUEST, "INVALID_NAME",
                    "Numele afișat trebuie să aibă între 2 și 80 de caractere.");
        }
        return clean;
    }

    private static String cleanDeviceLabel(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }

    private static AccountException invalidCredentials() {
        return new AccountException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Email sau parolă incorectă.");
    }

    static String sha256Hex(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record UserRow(UUID id, String email, String displayName, String passwordHash, Instant createdAt) {}
    private record SessionAuthRow(UUID sessionId, UUID userId, String email, String displayName, Instant expiresAt, Instant lastUsedAt) {}
    private record IssuedSession(String rawToken, Instant expiresAt) {}
}
