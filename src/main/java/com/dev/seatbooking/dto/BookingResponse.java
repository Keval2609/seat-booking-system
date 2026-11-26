package com.dev.seatbooking.dto;

import com.dev.seatbooking.entity.BookingStatus;

import java.time.Instant;
import java.util.List;

public record BookingResponse(
        Long bookingId,
        Long eventId,
        Long holdId,
        BookingStatus status,
        int totalCents,
        List<Long> seatIds,
        Instant createdAt
) {}
