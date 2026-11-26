package com.dev.seatbooking.dto;

import jakarta.validation.constraints.NotNull;

public record ConfirmBookingRequest(@NotNull Long holdId) {}
