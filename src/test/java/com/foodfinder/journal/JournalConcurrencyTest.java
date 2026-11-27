package com.foodfinder.journal;

import com.foodfinder.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

/** Real transactions on separate connections: mocks cannot check these races. */
@IntegrationTest
@TestPropertySource(properties="foodfinder.journal.contributions-enabled=true")
class JournalConcurrencyTest {
    @Autowired JournalService service;
    @Autowired JdbcTemplate jdbc;
    String restaurant;
    JournalDtos.Submit request;

    @BeforeEach void seed() throws Exception {
        restaurant = "race-" + UUID.randomUUID();
        jdbc.update("INSERT INTO restaurant(restaurant_key, name, city, status) VALUES (?, 'Concurrency fixture', 'Test', 'ACTIVE')", restaurant);
        request = new JournalDtos.Submit(UUID.randomUUID(), restaurant, null, "Test meal",
                LocalDate.of(2026,9,22), JournalApiTest.jpeg(), true);
    }
    @AfterEach void cleanup() {
        jdbc.update("DELETE FROM journal_photo_review WHERE submission_id IN (SELECT id FROM journal_photo_submission WHERE restaurant_key=?)", restaurant);
        jdbc.update("DELETE FROM journal_photo_submission WHERE restaurant_key=?", restaurant);
        jdbc.update("DELETE FROM restaurant WHERE restaurant_key=?", restaurant);
    }

    @Test @Timeout(30) void duplicateRequestsCreateExactlyOneCanonicalPhoto() throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(); return service.submit(request, JournalApiTest.TOKEN); });
            var second = pool.submit(() -> { gate.await(); return service.submit(request, JournalApiTest.TOKEN); });
            gate.countDown();
            var a = first.get(15, TimeUnit.SECONDS);
            var b = second.get(15, TimeUnit.SECONDS);
            assertThat(a.created()).isNotEqualTo(b.created());
            assertThat(a.contribution()).isEqualTo(b.contribution());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM photo WHERE photo_key=?", Integer.class, "journal-"+request.id())).isEqualTo(1);
    }

    @Test @Timeout(30) void withdrawalRacingReviewIsTerminal() throws Exception {
        service.submit(request, JournalApiTest.TOKEN);
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var reviewing = pool.submit(() -> {
                gate.await();
                try { service.review(request.id(), new JournalDtos.Review("approve", null, null, 0L), "reviewer"); }
                catch (JournalException expected) { assertThat(expected.status()).isEqualTo(409); }
                return true;
            });
            var withdrawing = pool.submit(() -> { gate.await(); return service.withdraw(request.id(), JournalApiTest.TOKEN); });
            gate.countDown();
            reviewing.get(15, TimeUnit.SECONDS);
            assertThat(withdrawing.get(15, TimeUnit.SECONDS).status()).isEqualTo("withdrawn");
        }
        assertThat(service.get(request.id(), JournalApiTest.TOKEN).status()).isEqualTo("withdrawn");
        assertThatThrownBy(() -> service.image(request.id(), false)).isInstanceOfSatisfying(JournalException.class,
                e -> assertThat(e.status()).isEqualTo(404));
        assertThat(jdbc.queryForObject("SELECT status FROM photo WHERE photo_key=?", String.class, "journal-"+request.id())).isEqualTo("ARCHIVED");
    }
}
