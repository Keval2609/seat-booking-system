package com.dev.seatbooking.service;

import com.dev.seatbooking.dto.BookingResponse;
import com.dev.seatbooking.entity.BookingStatus;
import com.dev.seatbooking.error.ApiException;
import com.dev.seatbooking.error.EventClosedException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class BookingService {

    private final JdbcClient jdbc;

    public BookingService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public BookingResponse confirm(Long userId, Long holdId) {
        Long eventId = jdbc.sql("""
                UPDATE holds
                SET status = 'CONVERTED'
                WHERE id = :holdId
                  AND user_id = :userId
                  AND status = 'ACTIVE'
                  AND expires_at > clock_timestamp()
                RETURNING event_id
                """)
                .param("holdId", holdId)
                .param("userId", userId)
                .query(Long.class)
                .optional()
                .orElse(null);

        if (eventId == null) {
            throwHoldFailure(userId, holdId);
        }

        Boolean open = jdbc.sql("SELECT starts_at > clock_timestamp() FROM events WHERE id = :id")
                .param("id", eventId)
                .query(Boolean.class)
                .single();
        if (!open) {
            throw new EventClosedException();
        }

        record ClaimedSeat(Long id, int priceCents) {}

        List<ClaimedSeat> claimed = jdbc.sql("""
                UPDATE seats
                SET status = 'BOOKED', hold_id = NULL, version = version + 1
                WHERE hold_id = :holdId AND status = 'HELD'
                RETURNING id, price_cents
                """)
                .param("holdId", holdId)
                .query((rs, n) -> new ClaimedSeat(rs.getLong("id"), rs.getInt("price_cents")))
                .list();

        if (claimed.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "HOLD_NOT_ACTIVE", "Hold has no held seats");
        }

        int totalCents = claimed.stream().mapToInt(ClaimedSeat::priceCents).sum();
        List<Long> seatIds = claimed.stream().map(ClaimedSeat::id).sorted().toList();

        record CreatedBooking(Long id, OffsetDateTime createdAt) {}
        CreatedBooking booking = jdbc.sql("""
                INSERT INTO bookings (user_id, event_id, hold_id, status, total_cents)
                VALUES (:userId, :eventId, :holdId, 'CONFIRMED', :totalCents)
                RETURNING id, created_at
                """)
                .param("userId", userId)
                .param("eventId", eventId)
                .param("holdId", holdId)
                .param("totalCents", totalCents)
                .query((rs, n) -> new CreatedBooking(
                        rs.getLong("id"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .single();

        for (Long seatId : seatIds) {
            jdbc.sql("""
                    INSERT INTO booking_items (booking_id, seat_id, status)
                    VALUES (:bookingId, :seatId, 'ACTIVE')
                    """)
                    .param("bookingId", booking.id())
                    .param("seatId", seatId)
                    .update();
        }

        return new BookingResponse(
                booking.id(),
                eventId,
                holdId,
                BookingStatus.CONFIRMED,
                totalCents,
                seatIds,
                booking.createdAt().toInstant()
        );
    }

    @Transactional(readOnly = true)
    public List<BookingResponse> listMyBookings(Long userId) {
        record BookingRow(Long id, Long eventId, Long holdId, BookingStatus status, int totalCents, OffsetDateTime createdAt) {}

        List<BookingRow> rows = jdbc.sql("""
                SELECT id, event_id, hold_id, status, total_cents, created_at
                FROM bookings
                WHERE user_id = :userId
                ORDER BY created_at DESC, id DESC
                """)
                .param("userId", userId)
                .query((rs, n) -> new BookingRow(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getLong("hold_id"),
                        BookingStatus.valueOf(rs.getString("status")),
                        rs.getInt("total_cents"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();

        if (rows.isEmpty()) {
            return List.of();
        }

        List<Long> bookingIds = rows.stream().map(BookingRow::id).toList();
        Map<Long, List<Long>> seatsByBooking = new HashMap<>();
        jdbc.sql("""
                SELECT booking_id, seat_id
                FROM booking_items
                WHERE booking_id IN (:bookingIds)
                ORDER BY seat_id
                """)
                .param("bookingIds", bookingIds)
                .query(rs -> {
                    long bId = rs.getLong("booking_id");
                    long sId = rs.getLong("seat_id");
                    seatsByBooking.computeIfAbsent(bId, k -> new ArrayList<>()).add(sId);
                });

        return rows.stream()
                .map(r -> new BookingResponse(
                        r.id(),
                        r.eventId(),
                        r.holdId(),
                        r.status(),
                        r.totalCents(),
                        seatsByBooking.getOrDefault(r.id(), List.of()),
                        r.createdAt().toInstant()))
                .toList();
    }

    @Transactional
    public void cancel(Long userId, Long bookingId) {
        int won = jdbc.sql("""
                UPDATE bookings
                SET status = 'CANCELLED'
                WHERE id = :bookingId AND user_id = :userId AND status = 'CONFIRMED'
                """)
                .param("bookingId", bookingId)
                .param("userId", userId)
                .update();

        if (won == 0) {
            record BookingState(Long userId, String status) {}
            BookingState state = jdbc.sql("SELECT user_id, status FROM bookings WHERE id = :id")
                    .param("id", bookingId)
                    .query((rs, n) -> new BookingState(rs.getLong("user_id"), rs.getString("status")))
                    .optional()
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND", "Booking not found"));
            if (!userId.equals(state.userId())) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Booking not owned by user");
            }
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_NOT_CONFIRMED", "Booking is already cancelled");
        }

        List<Long> seatIds = jdbc.sql("""
                UPDATE booking_items
                SET status = 'CANCELLED'
                WHERE booking_id = :bookingId AND status = 'ACTIVE'
                RETURNING seat_id
                """)
                .param("bookingId", bookingId)
                .query(Long.class)
                .list();

        if (!seatIds.isEmpty()) {
            jdbc.sql("""
                    UPDATE seats
                    SET status = 'AVAILABLE', version = version + 1
                    WHERE id IN (:seatIds) AND status = 'BOOKED'
                    """)
                    .param("seatIds", seatIds)
                    .update();
        }
    }

    private void throwHoldFailure(Long userId, Long holdId) {
        record HoldState(Long userId, String status, boolean expired) {}
        HoldState state = jdbc.sql("""
                SELECT user_id, status, expires_at <= clock_timestamp() AS expired
                FROM holds
                WHERE id = :id
                """)
                .param("id", holdId)
                .query((rs, n) -> new HoldState(
                        rs.getLong("user_id"),
                        rs.getString("status"),
                        rs.getBoolean("expired")))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "HOLD_NOT_FOUND", "Hold not found"));

        if (!userId.equals(state.userId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "HOLD_NOT_OWNED", "Hold not owned by user");
        }
        if ("EXPIRED".equals(state.status()) || ("ACTIVE".equals(state.status()) && state.expired())) {
            throw new ApiException(HttpStatus.CONFLICT, "HOLD_EXPIRED", "Hold has expired");
        }
        throw new ApiException(HttpStatus.CONFLICT, "HOLD_NOT_ACTIVE", "Hold is not active");
    }
}
