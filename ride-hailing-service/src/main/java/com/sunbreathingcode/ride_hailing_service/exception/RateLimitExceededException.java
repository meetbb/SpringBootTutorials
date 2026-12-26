package com.sunbreathingcode.ride_hailing_service.exception;

public class RateLimitExceededException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitExceededException(String driverId, long retryAfterSeconds) {
        super("Too many location updates from driver " + driverId);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
