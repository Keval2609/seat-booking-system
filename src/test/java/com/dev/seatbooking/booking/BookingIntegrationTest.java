package com.dev.seatbooking.booking;

import com.dev.seatbooking.TestcontainersConfig;
import com.dev.seatbooking.entity.Role;
import com.dev.seatbooking.entity.User;
import com.dev.seatbooking.repository.UserRepository;
import com.dev.seatbooking.security.JwtService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
class BookingIntegrationTest {

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void clean() {
        jdbc.sql("TRUNCATE booking_items, bookings, idempotency_keys, seats, holds, events, users RESTART IDENTITY CASCADE")
                .update();
    }

    private User newUser(Role role) {
        return users.save(new User(UUID.randomUUID() + "@b.com", "h", role));
    }

    private String token(User u) {
        return jwt.issue(u).accessToken();
    }

    private Long newEvent(Long adminId, int seatCount, String startsAtOffset) {
        Long eventId = jdbc.sql("""
                INSERT INTO events (name, venue, starts_at, created_by)
                VALUES ('Concert', 'Arena', clock_timestamp() + CAST(:offset AS interval), :a)
                RETURNING id
                """)
                .param("offset", startsAtOffset)
                .param("a", adminId)
                .query(Long.class)
                .single();
        if (seatCount > 0) {
            jdbc.sql("""
                    INSERT INTO seats (event_id, label, price_cents)
                    SELECT :e, 'S' || n, 2500 FROM generate_series(1, :n) AS g(n)
                    """)
                    .param("e", eventId)
                    .param("n", seatCount)
                    .update();
        }
        return eventId;
    }

    private List<Long> seatIds(Long eventId) {
        return jdbc.sql("SELECT id FROM seats WHERE event_id = :e ORDER BY id")
                .param("e", eventId)
                .query(Long.class)
                .list();
    }

    private Long createHold(String userToken, Long eventId, List<Long> seats) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/events/" + eventId + "/holds")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seatIds\":" + seats + "}"))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(r.getResponse().getContentAsString(), "$.holdId")).longValue();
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

    @Test
    @DisplayName("T4: Confirm after hold expiry returns 409 HOLD_EXPIRED")
    void t4_confirmExpiredHold() throws Exception {
        Long adminId = newUser(Role.ADMIN).getId();
        User user = newUser(Role.USER);
        String userToken = token(user);
        Long eventId = newEvent(adminId, 1, "7 days");
        Long seatId = seatIds(eventId).getFirst();
        Long holdId = createHold(userToken, eventId, List.of(seatId));

        jdbc.sql("UPDATE holds SET expires_at = clock_timestamp() - interval '10 seconds' WHERE id = :id")
                .param("id", holdId)
                .update();

        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdId + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is("HOLD_EXPIRED")));

        assertAllInvariantsClean();
    }

    @Test
    @DisplayName("T7: Cancel booking returns seats to AVAILABLE and allows rebooking")
    void t7_cancelAndRebook() throws Exception {
        Long adminId = newUser(Role.ADMIN).getId();
        String userAToken = token(newUser(Role.USER));
        String userBToken = token(newUser(Role.USER));
        Long eventId = newEvent(adminId, 2, "7 days");
        List<Long> seats = seatIds(eventId);

        Long holdA = createHold(userAToken, eventId, seats);
        MvcResult bookedA = mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userAToken)
                        .header("Idempotency-Key", "k-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdA + "}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status", is("CONFIRMED")))
                .andExpect(jsonPath("$.totalCents", is(5000)))
                .andExpect(jsonPath("$.seatIds", hasSize(2)))
                .andReturn();

        Long bookingAId = ((Number) JsonPath.read(bookedA.getResponse().getContentAsString(), "$.bookingId")).longValue();

        mockMvc.perform(get("/api/bookings/me")
                        .header("Authorization", "Bearer " + userAToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].status", is("CONFIRMED")));

        mockMvc.perform(delete("/api/bookings/" + bookingAId)
                        .header("Authorization", "Bearer " + userAToken))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/bookings/me")
                        .header("Authorization", "Bearer " + userAToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status", is("CANCELLED")));

        Long holdB = createHold(userBToken, eventId, seats);
        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userBToken)
                        .header("Idempotency-Key", "k-b")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdB + "}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status", is("CONFIRMED")));

        assertAllInvariantsClean();
    }

    @Test
    @DisplayName("T9: Partial unique index uq_active_seat_booking rejects duplicate active booking item")
    void t9_duplicateActiveBookingItemRejected() throws Exception {
        Long adminId = newUser(Role.ADMIN).getId();
        User userA = newUser(Role.USER);
        User userB = newUser(Role.USER);
        Long eventId = newEvent(adminId, 1, "7 days");
        Long seatId = seatIds(eventId).getFirst();

        Long holdA = createHold(token(userA), eventId, List.of(seatId));
        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + token(userA))
                        .header("Idempotency-Key", "k-t9")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdA + "}"))
                .andExpect(status().isCreated());

        Long holdB = jdbc.sql("""
                INSERT INTO holds (user_id, event_id, status, expires_at)
                VALUES (:u, :e, 'CONVERTED', clock_timestamp() + interval '5 minutes')
                RETURNING id
                """).param("u", userB.getId()).param("e", eventId).query(Long.class).single();

        Long bookingB = jdbc.sql("""
                INSERT INTO bookings (user_id, event_id, hold_id, status, total_cents)
                VALUES (:u, :e, :h, 'CONFIRMED', 2500)
                RETURNING id
                """).param("u", userB.getId()).param("e", eventId).param("h", holdB).query(Long.class).single();

        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO booking_items (booking_id, seat_id, status)
                VALUES (:b, :s, 'ACTIVE')
                """).param("b", bookingB).param("s", seatId).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("T10: Hold and confirm after event starts_at return 409 EVENT_CLOSED")
    void t10_holdAndConfirmAfterEventStart() throws Exception {
        Long adminId = newUser(Role.ADMIN).getId();
        String userToken = token(newUser(Role.USER));

        Long pastEvent = newEvent(adminId, 1, "-1 minute");
        Long pastSeat = seatIds(pastEvent).getFirst();
        mockMvc.perform(post("/api/events/" + pastEvent + "/holds")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seatIds\":[" + pastSeat + "]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is("EVENT_CLOSED")));

        Long openEvent = newEvent(adminId, 1, "1 hour");
        Long openSeat = seatIds(openEvent).getFirst();
        Long holdId = createHold(userToken, openEvent, List.of(openSeat));

        jdbc.sql("UPDATE events SET starts_at = clock_timestamp() - interval '1 second' WHERE id = :id")
                .param("id", openEvent)
                .update();

        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Idempotency-Key", "k-t10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdId + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is("EVENT_CLOSED")));

        assertAllInvariantsClean();
    }

    @Test
    @DisplayName("Missing Idempotency-Key, non-owned hold, and unknown hold return expected errors")
    void validationAndOwnershipChecks() throws Exception {
        Long adminId = newUser(Role.ADMIN).getId();
        String userAToken = token(newUser(Role.USER));
        String userBToken = token(newUser(Role.USER));
        Long eventId = newEvent(adminId, 1, "7 days");
        Long seatId = seatIds(eventId).getFirst();
        Long holdA = createHold(userAToken, eventId, List.of(seatId));

        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdA + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("VALIDATION_FAILED")));

        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userBToken)
                        .header("Idempotency-Key", "k-owned")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":" + holdA + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("HOLD_NOT_OWNED")));

        mockMvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + userAToken)
                        .header("Idempotency-Key", "k-missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holdId\":999999}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is("HOLD_NOT_FOUND")));
    }
}
