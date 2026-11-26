package com.dev.seatbooking.controller;

import com.dev.seatbooking.dto.BookingResponse;
import com.dev.seatbooking.dto.ConfirmBookingRequest;
import com.dev.seatbooking.service.BookingService;
import com.dev.seatbooking.service.IdempotencyService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class BookingController {

    private final BookingService bookingService;
    private final IdempotencyService idempotencyService;

    public BookingController(BookingService bookingService, IdempotencyService idempotencyService) {
        this.bookingService = bookingService;
        this.idempotencyService = idempotencyService;
    }

    @PostMapping("/api/bookings")
    @ResponseStatus(HttpStatus.CREATED)
    public BookingResponse confirm(@Valid @RequestBody ConfirmBookingRequest req,
                                   @RequestHeader("Idempotency-Key") String idempotencyKey,
                                   @AuthenticationPrincipal Jwt jwt) {
        Long userId = Long.valueOf(jwt.getSubject());
        return idempotencyService.execute(
                userId,
                idempotencyKey,
                "holdId:" + req.holdId(),
                () -> bookingService.confirm(userId, req.holdId()));
    }

    @GetMapping("/api/bookings/me")
    public List<BookingResponse> myBookings(@AuthenticationPrincipal Jwt jwt) {
        Long userId = Long.valueOf(jwt.getSubject());
        return bookingService.listMyBookings(userId);
    }

    @DeleteMapping("/api/bookings/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@PathVariable Long id, @AuthenticationPrincipal Jwt jwt) {
        Long userId = Long.valueOf(jwt.getSubject());
        bookingService.cancel(userId, id);
    }
}
