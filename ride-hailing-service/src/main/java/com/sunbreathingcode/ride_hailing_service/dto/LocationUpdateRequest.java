package com.sunbreathingcode.ride_hailing_service.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

public record LocationUpdateRequest(@NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
                                    @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng) {
}
