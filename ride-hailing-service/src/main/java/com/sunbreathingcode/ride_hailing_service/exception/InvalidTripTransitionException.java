package com.sunbreathingcode.ride_hailing_service.exception;

import com.sunbreathingcode.ride_hailing_service.model.TripStatus;

public class InvalidTripTransitionException extends RuntimeException {
    public InvalidTripTransitionException(TripStatus from, TripStatus to) {
        super("Cannot move a trip from " + from + " to " + to);
    }
}
