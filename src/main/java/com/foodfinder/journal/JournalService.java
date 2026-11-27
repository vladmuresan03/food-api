package com.foodfinder.journal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.foodfinder.journal.JournalDtos.*;

@Service
public class JournalService {
    private final JdbcTemplate jdbc;
    private final boolean enabled;
    @Value("${foodfinder.journal.max-pending:500}") private long maxPending = 500;
    @Value("${foodfinder.journal.max-stored-bytes:536870912}") private long maxStoredBytes = 536870912;
    public JournalService(JdbcTemplate jdbc,
            @Value("${foodfinder.journal.contributions-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }
    public boolean contributionsEnabled() { return enabled; }

    public List<Location> locations() {
        return jdbc.query("""
                SELECT restaurant_key, name, address_line, city, latitude, longitude
                FROM restaurant WHERE status='ACTIVE' ORDER BY lower(name), restaurant_key
                """, (r, n) -> new Location(r.getString("restaurant_key"), r.getString("restaurant_key"),
                r.getString("name"), address(r.getString("address_line"), r.getString("city")),
                r.getBigDecimal("latitude"), r.getBigDecimal("longitude")));
    }

    public List<Dish> dishes(String locationId) {
        restaurant(locationId);
        return jdbc.query("""
                SELECT p.product_key, p.name, p.description, o.price, o.currency,
                       (p.status='ACTIVE' AND COALESCE(o.available, false)) AS available
                FROM product p JOIN restaurant r ON r.id=p.restaurant_id
                LEFT JOIN LATERAL (
                    SELECT mi.price, mi.currency, mi.available
                    FROM menu_item mi JOIN menu m ON m.id=mi.menu_id
                    WHERE mi.product_id=p.id AND m.status='PUBLISHED'
                      AND (m.valid_from IS NULL OR m.valid_from<=current_date)
                      AND (m.valid_to IS NULL OR m.valid_to>=current_date)
                    ORDER BY mi.available DESC, m.updated_at DESC, mi.id DESC LIMIT 1
                ) o ON true
                WHERE r.restaurant_key=? AND p.status='ACTIVE'
                  AND EXISTS (SELECT 1 FROM menu_item published_item JOIN menu published_menu
                      ON published_menu.id=published_item.menu_id
                      WHERE published_item.product_id=p.id AND published_menu.status='PUBLISHED')
                ORDER BY lower(p.name), p.product_key
                """, (r, n) -> new Dish(r.getString("product_key"), locationId, r.getString("name"),
                r.getString("description"), r.getBigDecimal("price") == null ? null : r.getBigDecimal("price").toPlainString(),
                r.getString("currency"), r.getBoolean("available"), null), locationId);
    }

    @Transactional
    public Submitted submit(Submit request, String token) {
        if (!enabled) throw new JournalException(503, "Photo contributions are not enabled yet");
        if (request.visitedOn().getYear() < 1900 || request.visitedOn().getYear() > 2100)
            throw new JournalException(400, "Visit date is outside the supported range");
        String ownerHash = tokenHash(token);
        var image = JournalImage.prepare(request.imageBase64());
        String requestHash = JournalImage.requestHash(request, image.originalHash());
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                request.id().toString());
        var existing = rows(" WHERE s.id=? FOR UPDATE OF s", request.id());
        if (!existing.isEmpty()) {
            Row row = existing.getFirst();
            owner(row, ownerHash);
            if (!row.requestHash.equals(requestHash))
                throw new JournalException(409, "Contribution ID already used with different content");
            return new Submitted(dto(row), false);
        }
        // Concurrent uploads must not each observe the same remaining quota.
        // The per-ID retry check above exempts exact retries from admission limits.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(614069833410::bigint)", Object.class);
        Long pending = jdbc.queryForObject("SELECT count(*) FROM journal_photo_submission WHERE status='pending'", Long.class);
        Long stored = jdbc.queryForObject("SELECT COALESCE(sum(octet_length(jpeg_bytes)), 0) FROM journal_photo_submission", Long.class);
        if (pending >= maxPending || image.bytes().length > maxStoredBytes - stored)
            throw new JournalException(503, "Photo contribution capacity reached; please retry later");
        Restaurant restaurant = restaurant(request.locationId());
        Product product = product(restaurant.id, request.dishId());
        String photoKey = "journal-" + request.id();
        Long photoId = jdbc.queryForObject("""
                INSERT INTO photo(photo_key, restaurant_id, source_type, storage_key, mime_type,
                    width, height, is_primary, status, sha256, updated_by)
                VALUES (?, ?, 'USER_CONTRIBUTED', ?, 'image/jpeg', ?, ?, false, 'ARCHIVED', ?, 'journal-contributor')
                RETURNING id
                """, Long.class, photoKey, restaurant.id, "journal-contributions/" + request.id() + ".jpg",
                image.width(), image.height(), image.storedHash());
        jdbc.update("""
                INSERT INTO journal_photo_submission(id, photo_id, restaurant_id, claimed_product_id,
                    restaurant_key, restaurant_name, claimed_product_key, claimed_product_name,
                    owner_token_hash, request_hash, declared_dish_name, visited_on, jpeg_bytes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, request.id(), photoId, restaurant.id, product == null ? null : product.id,
                request.locationId(), restaurant.name, request.dishId(), product == null ? null : product.name,
                ownerHash, requestHash, request.declaredDishName(), request.visitedOn(), image.bytes());
        return new Submitted(dto(row(request.id(), false)), true);
    }

    public Contribution get(UUID id, String token) {
        Row row = row(id, false);
        owner(row, tokenHash(token));
        return dto(row);
    }

    @Transactional
    public Contribution withdraw(UUID id, String token) {
        Row row = row(id, true);
        owner(row, tokenHash(token));
        if (!row.status.equals("withdrawn")) {
            jdbc.update("UPDATE journal_photo_submission SET status='withdrawn', jpeg_bytes=NULL, withdrawn_at=now(), revision=revision+1 WHERE id=?", id);
            jdbc.update("UPDATE photo SET status='ARCHIVED', is_primary=false, updated_at=now(), updated_by='journal-contributor' WHERE id=?", row.photoId);
            jdbc.update("INSERT INTO journal_photo_review(submission_id, decision, reviewer) VALUES (?, 'withdrawn', 'contributor')", id);
        }
        return dto(row(id, false));
    }

    public List<AdminContribution> queue(String status, int limit, int offset) {
        return rows(" WHERE s.status=? ORDER BY s.created_at, s.id LIMIT ? OFFSET ?", status, limit, offset)
                .stream().map(this::adminDto).toList();
    }

    @Transactional
    public AdminContribution review(UUID id, Review request, String reviewer) {
        Row row = row(id, true);
        String status = request.decision().equals("approve") ? "approved" : "rejected";
        String productKey = status.equals("approved") ? request.dishId() : null;
        String reason = request.reason() == null || request.reason().isBlank() ? null : request.reason().trim();
        if (status.equals("rejected") && reason == null)
            throw new JournalException(400, "A rejection reason is required");
        if (row.status.equals("withdrawn"))
            throw new JournalException(409, "A withdrawn contribution cannot be published again");
        if (row.status.equals(status) && Objects.equals(row.reviewedProductKey, productKey)
                && Objects.equals(row.reviewNote, reason)) return adminDto(row);
        if (!Objects.equals(request.expectedRevision(), row.revision))
            throw new JournalException(409, "This contribution changed; reload it before reviewing");
        if (row.restaurantId == null || row.photoId == null)
            throw new JournalException(409, "The restaurant or photo no longer exists");
        Product product = product(row.restaurantId, productKey);
        jdbc.update("""
                UPDATE journal_photo_submission SET status=?, reviewed_product_id=?, reviewed_product_key=?,
                    reviewed_product_name=?, review_note=?, reviewed_by=?, reviewed_at=now(),
                    verification_source='REVIEWER_CONFIRMED', revision=revision+1 WHERE id=?
                """, status, product == null ? null : product.id, productKey,
                product == null ? null : product.name, reason, reviewer, id);
        jdbc.update("""
                UPDATE photo SET status=?, product_id=?, alt_text=?, updated_at=now(), updated_by=? WHERE id=?
                """, status.equals("approved") ? "ACTIVE" : "ARCHIVED", product == null ? null : product.id,
                product == null ? row.restaurantName : product.name, reviewer, row.photoId);
        jdbc.update("""
                INSERT INTO journal_photo_review(submission_id, decision, product_key, reviewer, reason)
                VALUES (?, ?, ?, ?, ?)
                """, id, status, productKey, reviewer, reason);
        return adminDto(row(id, false));
    }

    public List<Contribution> approved(String locationId, String dishId, int limit, int offset) {
        restaurant(locationId);
        return rows("""
                JOIN photo ph ON ph.id=s.photo_id
                WHERE s.restaurant_key=? AND s.status='approved' AND ph.status='ACTIVE'
                  AND (?::text IS NULL OR s.reviewed_product_key=?)
                ORDER BY s.created_at DESC, s.id LIMIT ? OFFSET ?
                """, locationId, dishId, dishId, limit, offset).stream().map(row -> {
                    Contribution d = dto(row);
                    return new Contribution(d.id(), d.status(), d.locationId(), d.dishId(), d.dishName(),
                            d.declaredDishName(), d.visitedOn(), null, d.imageUrl(), d.verification());
                }).toList();
    }

    public byte[] image(UUID id, boolean admin) {
        var images = jdbc.query("""
                SELECT s.jpeg_bytes FROM journal_photo_submission s LEFT JOIN photo ph ON ph.id=s.photo_id
                WHERE s.id=? AND s.jpeg_bytes IS NOT NULL
                  AND (? OR (s.status='approved' AND ph.status='ACTIVE'))
                """, (r, n) -> r.getBytes(1), id, admin);
        if (images.isEmpty()) throw new JournalException(404, "Photo not found");
        return images.getFirst();
    }

    public byte[] imageForPhoto(Long photoId) {
        var ids = jdbc.query("SELECT id FROM journal_photo_submission WHERE photo_id=?", (r, n) -> r.getObject(1, UUID.class), photoId);
        if (ids.isEmpty()) throw new JournalException(404, "Photo not found");
        return image(ids.getFirst(), false);
    }

    static String tokenHash(String authorization) {
        if (authorization == null || !authorization.matches("Bearer [A-Za-z0-9_-]{32,128}"))
            throw new JournalException(401, "A contribution owner token is required");
        return JournalImage.hash(authorization.substring(7));
    }

    private void owner(Row row, String hash) {
        if (!MessageDigest.isEqual(row.ownerHash.getBytes(StandardCharsets.US_ASCII), hash.getBytes(StandardCharsets.US_ASCII)))
            throw new JournalException(404, "Contribution not found");
    }

    private Restaurant restaurant(String key) {
        var results = jdbc.query("SELECT id, name FROM restaurant WHERE restaurant_key=? AND status='ACTIVE'",
                (r, n) -> new Restaurant(r.getLong("id"), r.getString("name")), key);
        if (results.isEmpty()) throw new JournalException(404, "Restaurant not found");
        return results.getFirst();
    }

    private Product product(Long restaurantId, String key) {
        if (key == null) return null;
        var results = jdbc.query("""
                SELECT p.id, p.name FROM product p WHERE p.product_key=? AND p.restaurant_id=? AND p.status='ACTIVE'
                  AND EXISTS (SELECT 1 FROM menu_item mi JOIN menu m ON m.id=mi.menu_id
                      WHERE mi.product_id=p.id AND m.status='PUBLISHED')
                """,
                (r, n) -> new Product(r.getLong("id"), r.getString("name")), key, restaurantId);
        if (results.isEmpty()) throw new JournalException(422, "Product must belong to the selected restaurant");
        return results.getFirst();
    }

    private List<Row> rows(String suffix, Object... args) {
        // Image bytes are never loaded by list/status/review requests.
        return jdbc.query("""
                SELECT s.id, s.photo_id, s.restaurant_id, s.restaurant_key, s.restaurant_name,
                    s.claimed_product_key, s.claimed_product_name, s.reviewed_product_key, s.reviewed_product_name,
                    s.owner_token_hash, s.request_hash, s.declared_dish_name, s.visited_on, s.status,
                    s.review_note, s.reviewed_by, s.created_at, s.verification_source, s.revision
                FROM journal_photo_submission s
                """ + suffix, (r, n) -> new Row(r), args);
    }
    private Row row(UUID id, boolean lock) {
        var results = rows(" WHERE s.id=?" + (lock ? " FOR UPDATE OF s" : ""), id);
        if (results.isEmpty()) throw new JournalException(404, "Contribution not found");
        return results.getFirst();
    }
    private Contribution dto(Row r) {
        boolean approved = r.status.equals("approved");
        return new Contribution(r.id, r.status, r.restaurantKey,
                approved ? r.reviewedProductKey : r.claimedProductKey,
                approved ? r.reviewedProductName : r.claimedProductName,
                r.declaredName, r.visitedOn, r.reviewNote,
                approved ? "/api/journal/photos/" + r.id + ".jpg" : null,
                approved ? "reviewer_confirmed" : null);
    }
    private AdminContribution adminDto(Row r) {
        Contribution d = dto(r);
        return new AdminContribution(r.id, r.status, r.restaurantKey, r.restaurantName,
                d.dishId(), d.dishName(), r.declaredName, r.visitedOn, r.reviewNote,
                r.status.equals("withdrawn") ? null : "/admin/api/journal/contributions/" + r.id + "/image.jpg",
                r.claimedProductKey, r.claimedProductName, r.createdAt, r.reviewedBy, d.verification(), r.revision);
    }
    private static String address(String address, String city) {
        return address == null || address.isBlank() ? city : address;
    }
    private record Restaurant(Long id, String name) { }
    private record Product(Long id, String name) { }
    private record Row(UUID id, Long photoId, Long restaurantId, String restaurantKey, String restaurantName,
                       String claimedProductKey, String claimedProductName, String reviewedProductKey,
                       String reviewedProductName, String ownerHash, String requestHash, String declaredName,
                       LocalDate visitedOn, String status, String reviewNote, String reviewedBy,
                       OffsetDateTime createdAt, String verificationSource, Long revision) {
        Row(ResultSet r) throws SQLException {
            this(r.getObject("id", UUID.class), r.getObject("photo_id", Long.class),
                    r.getObject("restaurant_id", Long.class), r.getString("restaurant_key"), r.getString("restaurant_name"),
                    r.getString("claimed_product_key"), r.getString("claimed_product_name"),
                    r.getString("reviewed_product_key"), r.getString("reviewed_product_name"),
                    r.getString("owner_token_hash"), r.getString("request_hash"), r.getString("declared_dish_name"),
                    r.getObject("visited_on", LocalDate.class), r.getString("status"), r.getString("review_note"),
                    r.getString("reviewed_by"), r.getObject("created_at", OffsetDateTime.class), r.getString("verification_source"), r.getLong("revision"));
        }
    }
}
