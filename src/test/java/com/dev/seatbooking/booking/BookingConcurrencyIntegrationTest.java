package com.dev.seatbooking.booking;

import com.dev.seatbooking.TestcontainersConfig;
import com.dev.seatbooking.entity.Role;
import com.dev.seatbooking.entity.User;
import com.dev.seatbooking.repository.UserRepository;
import com.dev.seatbooking.security.JwtService;
import com.dev.seatbooking.service.HoldExpirySweeper;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
class BookingConcurrencyIntegrationTest {

    record Outcome(int status, String body) {}

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired JdbcClient jdbc;
    @Autowired HoldExpirySweeper sweeper;

    @AfterEach
    void clean() {
        jdbc.sql("TRUNCATE booking_items, bookings, idempotency_keys, seats, holds, events, users RESTART IDENTITY CASCADE")
                .update();
    }

    private String token(Role role) {
        User u = users.save(new User(UUID.randomUUID() + "@bc.com", "h", role));
        return jwt.issue(u).accessToken();
    }

    private Long newEvent(int seatCount) {
        Long adminId = users.save(new User(UUID.randomUUID() + "@ba.com", "h", Role.ADMIN)).getId();
        Long eventId = jdbc.sql("""
                INSERT INTO events (name, venue, starts_at, created_by)
                VALUES ('Race', 'Hall', clock_timestamp() + interval '7 days', :a)
                RETURNING id
                """)
                .param("a", adminId)
                .query(Long.class)
                .single();
        jdbc.sql("""
                INSERT INTO seats (event_id, label, price_cents)
                SELECT :e, 'S' || n, 1500 FROM generate_series(1, :n) AS g(n)
                """)
                .param("e", eventId)
                .param("n", seatCount)
                .update();
        return eventId;
    }

    private List<Long> seatIds(Long eventId) {
        return jdbc.sql("SELECT id FROM seats WHERE event_id = :e ORDER BY id")
                .param("e", eventId)
                .query(Long.class)
                .list();
    }

    private Long createHold(String userToken, Long eventId, Long seatId) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/events/" + eventId + "/holds")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seatIds\":[" + seatId + "]}"))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(r.getResponse().getContentAsString(), "$.holdId")).longValue();
    }

    private Outcome confirm(String userToken, String idemKey, Long holdId) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdId + "}"))
                .andReturn();
        return new Outcome(r.getResponse().getStatus(), r.getResponse().getContentAsString());
    }

    private <T> List<T> race(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (Callable<T> t : tasks) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return t.call();
            }));
        }
        ready.await();
        go.countDown();
        List<T> out = new ArrayList<>();
        for (Future<T> f : futures) {
            out.add(f.get(60, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        return out;
    }

    private void assertAllInvariantsClean() {
        assertThat(jdbc.sql("""
                SELECT count(*) FROM seats s
                WHERE s.status = 'BOOKED'
                  AND NOT EXISTS (
                      SELECT 1 FROM booking_items bi
                      WHERE bi.seat_id = s.id AND bi.status = 'ACTIVE'
                  )
                """).query(Long.class).single()).isZero();

        assertThat(jdbc.sql("""
                SELECT count(*) FROM booking_items bi
                JOIN seats s ON s.id = bi.seat_id
                WHERE bi.status = 'ACTIVE' AND s.status <> 'BOOKED'
                """).query(Long.class).single()).isZero();

        assertThat(jdbc.sql("""
                SELECT count(*) FROM seats s
                JOIN holds h ON h.id = s.hold_id
                WHERE s.status = 'HELD' AND h.status <> 'ACTIVE'
                """).query(Long.class).single()).isZero();

        assertThat(jdbc.sql("""
                SELECT count(*) FROM holds h
                WHERE h.status = 'ACTIVE'
                  AND NOT EXISTS (SELECT 1 FROM seats s WHERE s.hold_id = h.id)
                """).query(Long.class).single()).isZero();
    }

    @RepeatedTest(30)
    @DisplayName("T5: Sweeper vs confirm race allows exactly one winner and leaves invariants clean")
    void t5_sweeperAndConfirmRace() throws Exception {
        Long eventId = newEvent(1);
        Long seatId = seatIds(eventId).getFirst();
        String userToken = token(Role.USER);
        Long holdId = createHold(userToken, eventId, seatId);

        jdbc.sql("UPDATE holds SET expires_at = clock_timestamp() - interval '1 millisecond' WHERE id = :id")
                .param("id", holdId)
                .update();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Future<Outcome> confirmFuture = pool.submit(() -> {
            ready.countDown();
            go.await();
            return confirm(userToken, "race-key-" + holdId, holdId);
        });
        Future<Integer> sweepFuture = pool.submit(() -> {
            ready.countDown();
            go.await();
            return sweeper.expireBatch();
        });

        ready.await();
        go.countDown();

        Outcome confirmOut = confirmFuture.get(30, TimeUnit.SECONDS);
        int swept = sweepFuture.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(confirmOut.status()).isIn(201, 409);

        String holdStatus = jdbc.sql("SELECT status FROM holds WHERE id = :id")
                .param("id", holdId).query(String.class).single();
        String seatStatus = jdbc.sql("SELECT status FROM seats WHERE id = :id")
                .param("id", seatId).query(String.class).single();
        Long bookings = jdbc.sql("SELECT count(*) FROM bookings WHERE hold_id = :id")
                .param("id", holdId).query(Long.class).single();

        if (confirmOut.status() == 201) {
            assertThat(holdStatus).isEqualTo("CONVERTED");
            assertThat(seatStatus).isEqualTo("BOOKED");
            assertThat(bookings).isEqualTo(1L);
            assertThat(swept).isZero();
        } else {
            assertThat(JsonPath.<String>read(confirmOut.body(), "$.code")).isEqualTo("HOLD_EXPIRED");
            assertThat(holdStatus).isEqualTo("EXPIRED");
            assertThat(seatStatus).isEqualTo("AVAILABLE");
            assertThat(bookings).isZero();
        }

        assertAllInvariantsClean();
    }

    @Test
    @DisplayName("T6: Same Idempotency-Key and same payload sent 10 times in parallel creates 1 booking")
    void t6_parallelSameKeySamePayload() throws Exception {
        Long eventId = newEvent(1);
        Long seatId = seatIds(eventId).getFirst();
        String userToken = token(Role.USER);
        Long holdId = createHold(userToken, eventId, seatId);
        String key = UUID.randomUUID().toString();

        List<Callable<Outcome>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> confirm(userToken, key, holdId));
        }

        List<Outcome> outcomes = race(tasks);

        assertThat(outcomes).allMatch(o -> o.status() == 201);
        List<Long> bookingIds = outcomes.stream()
                .map(o -> ((Number) JsonPath.read(o.body(), "$.bookingId")).longValue())
                .distinct()
                .toList();
        assertThat(bookingIds).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM bookings").query(Long.class).single()).isEqualTo(1L);
        assertAllInvariantsClean();
    }

    @Test
    @DisplayName("T6b: Same Idempotency-Key with different payload sequentially returns 422 IDEMPOTENCY_KEY_REUSED")
    void t6b_sequentialSameKeyDifferentPayload() throws Exception {
        Long eventId = newEvent(2);
        List<Long> seats = seatIds(eventId);
        String userToken = token(Role.USER);
        Long hold1 = createHold(userToken, eventId, seats.get(0));
        Long hold2 = createHold(userToken, eventId, seats.get(1));
        String key = "seq-reuse-key";

        Outcome first = confirm(userToken, key, hold1);
        assertThat(first.status()).isEqualTo(201);

        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + hold2 + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(jdbc.sql("SELECT count(*) FROM bookings").query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT status FROM holds WHERE id = :id").param("id", hold2).query(String.class).single())
                .isEqualTo("ACTIVE");
        assertAllInvariantsClean();
    }

    @Test
    @DisplayName("T6c: Same Idempotency-Key with different payloads concurrently creates at most 1 booking")
    void t6c_concurrentSameKeyDifferentPayloads() throws Exception {
        Long eventId = newEvent(10);
        List<Long> seats = seatIds(eventId);
        String userToken = token(Role.USER);
        List<Long> holds = new ArrayList<>();
        for (Long seatId : seats) {
            holds.add(createHold(userToken, eventId, seatId));
        }
        String key = "concurrent-mismatch-key";

        List<Callable<Outcome>> tasks = holds.stream()
                .map(h -> (Callable<Outcome>) () -> confirm(userToken, key, h))
                .toList();

        List<Outcome> outcomes = race(tasks);

        assertThat(outcomes).noneMatch(o -> o.status() >= 500);
        assertThat(outcomes.stream().filter(o -> o.status() == 201).count()).isEqualTo(1L);
        assertThat(outcomes.stream().filter(o -> o.status() == 422).count()).isEqualTo(9L);
        assertThat(jdbc.sql("SELECT count(*) FROM bookings").query(Long.class).single()).isEqualTo(1L);
        assertAllInvariantsClean();
    }
}
