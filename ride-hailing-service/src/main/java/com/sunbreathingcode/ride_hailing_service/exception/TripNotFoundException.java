package com.sunbreathingcode.ride_hailing_service.exception;

import java.util.UUID;

public class TripNotFoundException extends RuntimeException {
    public TripNotFoundException(UUID id) {
        super("Trip " + id + " not found");
    }
}
