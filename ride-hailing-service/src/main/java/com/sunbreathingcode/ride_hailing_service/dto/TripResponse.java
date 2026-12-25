package com.sunbreathingcode.ride_hailing_service.dto;

import com.sunbreathingcode.ride_hailing_service.model.Trip;
import com.sunbreathingcode.ride_hailing_service.model.TripStatus;

import java.util.UUID;

public record TripResponse(UUID id, String riderId, String driverId, TripStatus status) {
    // We never return the JPA entity itself. The DTO is the public contract.
    public static TripResponse from(Trip trip) {
        return new TripResponse(trip.getId(), trip.getRiderId(), trip.getDriverId(), trip.getStatus());
    }
}
