package com.foodfinder.group;

import com.foodfinder.personal.AnonymousSessions;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static com.foodfinder.publicapi.PublicApiService.BUCHAREST_ZONE;

@Service
public class MealPollService {
    public record NewPoll(@NotNull LocalDate date, @NotNull LocalTime departure,
                          @NotNull @Size(max = 80) String meetingPoint,
                          @Min(2) @Max(30) int expected,
                          @NotNull @Size(min = 1, max = 3) List<@NotNull @Pattern(regexp = "[0-9a-f]{64}") String> options) {}
    public record Ballot(@NotBlank @Size(max = 32) String nickname, @NotNull Boolean pass,
                         @NotNull @Size(max = 3) List<@NotBlank @Size(max = 120) String> choices) {}
    public record Decision(@NotNull @PositiveOrZero Long revision,
                           @NotBlank @Size(max = 120) String choice) {}

    public record Place(String key, String name, String address, String hours, String meal,
                        String details, String priceLabel) {}
    public record Vote(String nickname, List<String> choices, boolean mine) {}
    public record View(UUID id, LocalDate date, LocalTime departure, String meetingPoint,
                       int expected, boolean organizer, boolean departed, long revision,
                       List<Place> places, List<Vote> votes, Map<String, Integer> counts,
                       List<String> leaders, String winner) {}
    public record UserPollSummary(UUID id, LocalDate date, LocalTime departure, String meetingPoint,
                                  int expected, int voteCount, boolean organizer, boolean departed,
                                  String winnerKey, String winnerName, List<String> placeNames) {}
    private record Poll(String owner, UUID ownerUserId, LocalDate date, LocalTime time, String meeting, int expected,
                        long revision, String winner) {}

    private final JdbcTemplate db;
    private final LunchOptions menu;
    private final Clock clock;

    public MealPollService(JdbcTemplate db, LunchOptions menu, Clock clock) {
        this.db = db;
        this.menu = menu;
        this.clock = clock;
    }

    LocalDate today() { return LocalDate.now(clock.withZone(BUCHAREST_ZONE)); }

    LocalTime nowTime() { return LocalTime.now(clock.withZone(BUCHAREST_ZONE)); }

    public record DefaultSlot(LocalDate date, LocalTime time, boolean shiftedToNextWorkday) {}

    DefaultSlot defaultSlot(LocalDate requested) {
        LocalDate today = today();
        LocalDate last = today.plusDays(6);
        LocalTime now = nowTime();
        if (requested != null && !requested.isBefore(today) && !requested.isAfter(last)) {
            LocalTime t = suggestedTimeFor(requested, today, now);
            return new DefaultSlot(requested, t, false);
        }
        boolean isWeekend = today.getDayOfWeek().getValue() > 5;
        if (isWeekend || !now.isBefore(LocalTime.of(14, 30))) {
            LocalDate next = today.plusDays(1);
            while (next.getDayOfWeek().getValue() > 5 && next.isBefore(last)) {
                next = next.plusDays(1);
            }
            return new DefaultSlot(next, LocalTime.of(12, 15), true);
        }
        return new DefaultSlot(today, suggestedTimeFor(today, today, now), false);
    }

    private static LocalTime suggestedTimeFor(LocalDate day, LocalDate today, LocalTime now) {
        if (!day.equals(today) || now.isBefore(LocalTime.of(11, 55))) {
            return LocalTime.of(12, 15);
        }
        int totalMin = now.getHour() * 60 + now.getMinute() + 20;
        int rounded = ((totalMin + 14) / 15) * 15;
        int capped = Math.min(rounded, 14 * 60 + 45);
        return LocalTime.of(capped / 60, capped % 60);
    }

    private boolean departed(LocalDate day, LocalTime time) {
        return !day.atTime(time).atZone(BUCHAREST_ZONE).toInstant().isAfter(clock.instant());
    }

    private static String identity(UUID id, String token) {
        return token == null ? null : AnonymousSessions.hash(id + ":" + token);
    }

    private static String clean(String value) {
        if (value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Folosește text pe o singură linie.");
        }
        return value.strip();
    }

    @Transactional
    public UUID create(NewPoll request, String token) {
        return create(request, token, null);
    }

    @Transactional
    public UUID create(NewPoll request, String token, UUID ownerUserId) {
        LocalDate day = request.date();
        LocalTime time = request.departure();
        if (day.isBefore(today()) || day.isAfter(today().plusDays(6)) ||
                time.getSecond() != 0 || time.getNano() != 0 || departed(day, time)) {
            throw new IllegalArgumentException("Alege o oră viitoare din următoarele 7 zile, ora Clujului.");
        }
        var available = menu.on(day);
        var selected = new ArrayList<LunchOptions.Option>();
        var keys = new HashSet<String>();
        for (String id : request.options()) {
            var choice = available.stream().filter(o -> o.id().equals(id)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Meniul s-a schimbat. Reîncarcă pagina înainte de a propune."));
            if (choice.closesAt() != null && !time.isBefore(choice.closesAt())) {
                throw new IllegalArgumentException("La ora aleasă s-a terminat servirea la " + choice.venue() + ".");
            }
            if (!keys.add(choice.restaurantKey())) {
                throw new IllegalArgumentException("Alege un singur meniu pentru fiecare local.");
            }
            selected.add(choice);
        }
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO meal_poll(id,owner_hash,owner_user_id,meal_date,departure,meeting_point,expected,expires_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, id, identity(id, token), ownerUserId, day, time, clean(request.meetingPoint()), request.expected(),
                Timestamp.from(day.plusDays(1).atStartOfDay(BUCHAREST_ZONE).toInstant()));
        int position = 1;
        for (var c : selected) {
            db.update("""
                    INSERT INTO meal_poll_option(poll_id,position_no,restaurant_key,venue,address,hours,meal,details,price_label)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, id, position++, c.restaurantKey(), c.venue(), c.address(), c.hours(),
                    c.meal(), c.details(), c.priceLabel());
        }
        return id;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View read(UUID id, String token) {
        return snapshot(id, token, null, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View read(UUID id, String token, UUID viewerUserId) {
        return snapshot(id, token, viewerUserId, false);
    }

    // Serialize writes on the parent row, including the read used to determine a winner.
    private View snapshot(UUID id, String token, UUID viewerUserId, boolean lock) {
        String viewer = identity(id, token);
        var poll = db.query("SELECT * FROM meal_poll WHERE id=? AND expires_at>?" + (lock ? " FOR UPDATE" : ""),
                (r, n) -> new Poll(r.getString("owner_hash"), r.getObject("owner_user_id", UUID.class),
                        r.getObject("meal_date", LocalDate.class),
                        r.getObject("departure", LocalTime.class), r.getString("meeting_point"),
                        r.getInt("expected"), r.getLong("revision"), r.getString("winner")),
                id, Timestamp.from(clock.instant())).stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("Linkul nu există sau a expirat."));
        var places = db.query("SELECT * FROM meal_poll_option WHERE poll_id=? ORDER BY position_no",
                (r, n) -> new Place(r.getString("restaurant_key"), r.getString("venue"), r.getString("address"),
                        r.getString("hours"), r.getString("meal"), r.getString("details"),
                        r.getString("price_label")), id);
        var votes = db.query("SELECT * FROM meal_poll_vote WHERE poll_id=? ORDER BY nickname",
                (r, n) -> {
                    int mask = r.getInt("approvals");
                    var choices = new ArrayList<String>();
                    for (int i = 0; i < places.size(); i++) {
                        if ((mask & (1 << i)) != 0) choices.add(places.get(i).key());
                    }
                    UUID voteUid = r.getObject("voter_user_id", UUID.class);
                    boolean mine = (viewer != null && viewer.equals(r.getString("voter_hash")))
                            || (viewerUserId != null && viewerUserId.equals(voteUid));
                    return new Vote(r.getString("nickname"), choices, mine);
                }, id);
        var counts = new LinkedHashMap<String,Integer>();
        for (var p : places) counts.put(p.key(), 0);
        for (var vote : votes) for (String key : vote.choices()) counts.merge(key, 1, Integer::sum);
        int max = Collections.max(counts.values());
        var leaders = counts.keySet().stream().filter(k -> max > 0 && counts.get(k) == max).toList();
        boolean isOrganizer = (viewer != null && viewer.equals(poll.owner()))
                || (viewerUserId != null && viewerUserId.equals(poll.ownerUserId()));
        return new View(id, poll.date(), poll.time(), poll.meeting(), poll.expected(), isOrganizer,
                departed(poll.date(), poll.time()), poll.revision(), places, votes, counts, leaders, poll.winner());
    }

    private static void requireOpen(View view) {
        if (view.departed()) throw new IllegalStateException("Ora plecării a trecut.");
        if (view.winner() != null) throw new IllegalStateException("Grupul a ales deja locul.");
    }

    @Transactional
    public View vote(UUID id, String token, Ballot ballot) {
        return vote(id, token, null, ballot);
    }

    @Transactional
    public View vote(UUID id, String token, UUID voterUserId, Ballot ballot) {
        var current = snapshot(id, token, voterUserId, true);
        requireOpen(current);
        String name = clean(ballot.nickname());
        boolean editing = current.votes().stream().anyMatch(Vote::mine);
        if (!editing && current.votes().size() >= current.expected()) {
            throw new IllegalStateException("Grupul are deja toate răspunsurile.");
        }
        if (current.votes().stream().anyMatch(v -> !v.mine() && name.equalsIgnoreCase(v.nickname()))) {
            throw new IllegalStateException("Acest nume este deja folosit. Alege altul.");
        }
        int mask = 0;
        for (int i = 0; i < current.places().size(); i++) {
            if (ballot.choices().contains(current.places().get(i).key())) mask |= 1 << i;
        }
        if (ballot.pass() != ballot.choices().isEmpty() || Integer.bitCount(mask) != ballot.choices().size()) {
            throw new IllegalArgumentException("Alege localuri distincte din propunere sau apasă Pas.");
        }
        String voter = identity(id, token);
        if (editing) {
            int updated = db.update("UPDATE meal_poll_vote SET nickname=?, approvals=?, voter_user_id=COALESCE(voter_user_id, ?) WHERE poll_id=? AND voter_hash=?",
                    name, mask, voterUserId, id, voter);
            if (updated == 0 && voterUserId != null) {
                db.update("UPDATE meal_poll_vote SET nickname=?, approvals=? WHERE poll_id=? AND voter_user_id=?",
                        name, mask, id, voterUserId);
            }
        } else {
            db.update("INSERT INTO meal_poll_vote(poll_id,voter_hash,voter_user_id,nickname,approvals) VALUES (?,?,?,?,?)",
                    id, voter, voterUserId, name, mask);
        }
        db.update("UPDATE meal_poll SET revision=revision+1 WHERE id=?", id);
        return snapshot(id, token, voterUserId, false);
    }

    @Transactional
    public View decide(UUID id, String token, Decision decision) {
        return decide(id, token, null, decision);
    }

    @Transactional
    public View decide(UUID id, String token, UUID viewerUserId, Decision decision) {
        var current = snapshot(id, token, viewerUserId, true);
        if (!current.organizer()) throw new NotOrganizer();
        requireOpen(current);
        if (current.revision() != decision.revision()) {
            throw new IllegalStateException("Voturile s-au schimbat. Verifică rezultatul actualizat.");
        }
        if (current.leaders().isEmpty() || !current.leaders().contains(decision.choice())) {
            throw new IllegalStateException("Așteaptă cel puțin un vot și alege unul dintre localurile de pe primul loc.");
        }
        db.update("UPDATE meal_poll SET winner=?, revision=revision+1 WHERE id=?", decision.choice(), id);
        return snapshot(id, token, viewerUserId, false);
    }

    @Transactional(readOnly = true)
    public List<UserPollSummary> listUserPolls(UUID userId) {
        if (userId == null) return List.of();
        Instant now = clock.instant();
        List<UserPollRow> rows = db.query("""
                SELECT p.id, p.owner_user_id, p.meal_date, p.departure, p.meeting_point,
                       p.expected, p.winner,
                       (SELECT COUNT(*) FROM meal_poll_vote v WHERE v.poll_id = p.id) AS vote_count
                FROM meal_poll p
                WHERE p.expires_at > ?
                  AND (p.owner_user_id = ?
                       OR EXISTS (SELECT 1 FROM meal_poll_vote v WHERE v.poll_id = p.id AND v.voter_user_id = ?))
                ORDER BY p.meal_date ASC, p.departure ASC
                LIMIT 20
                """, (rs, n) -> new UserPollRow(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, LocalDate.class),
                rs.getObject(4, LocalTime.class),
                rs.getString(5),
                rs.getInt(6),
                rs.getString(7),
                rs.getInt(8)
        ), Timestamp.from(now), userId, userId);

        List<UserPollSummary> result = new ArrayList<>(rows.size());
        for (UserPollRow row : rows) {
            List<Map.Entry<String, String>> opts = db.query(
                    "SELECT restaurant_key, venue FROM meal_poll_option WHERE poll_id = ? ORDER BY position_no",
                    (rs, n) -> Map.entry(rs.getString(1), rs.getString(2)),
                    row.id());
            List<String> placeNames = opts.stream().map(Map.Entry::getValue).toList();
            String winnerName = null;
            if (row.winner() != null) {
                winnerName = opts.stream()
                        .filter(e -> row.winner().equals(e.getKey()))
                        .map(Map.Entry::getValue)
                        .findFirst()
                        .orElse(row.winner());
            }
            result.add(new UserPollSummary(
                    row.id(), row.date(), row.time(), row.meeting(), row.expected(),
                    row.voteCount(), userId.equals(row.ownerUserId()),
                    departed(row.date(), row.time()), row.winner(), winnerName, placeNames
            ));
        }
        return result;
    }

    private record UserPollRow(UUID id, UUID ownerUserId, LocalDate date, LocalTime time,
                               String meeting, int expected, String winner, int voteCount) {}

    static class NotOrganizer extends RuntimeException {}

    @Scheduled(fixedDelay = 3600000, initialDelay = 60000)
    public void purgeExpired() {
        db.update("DELETE FROM meal_poll WHERE expires_at<=?", Timestamp.from(clock.instant()));
    }
}
