package com.sunbreathingcode.ride_hailing_service.dto;

import com.sunbreathingcode.ride_hailing_service.model.TripStatus;

import java.time.Instant;
import java.util.UUID;

// The 3 columns the trip-history list needs. Not a managed entity, so Hibernate does no change tracking.
public record TripSummary(UUID id, TripStatus status, Instant requestedAt) {
}
