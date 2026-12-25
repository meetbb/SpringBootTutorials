package com.sunbreathingcode.ride_hailing_service.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record CreateTripRequest(@NotBlank String riderId,
                                @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double pickupLat,
                                @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double pickupLng) {
}
