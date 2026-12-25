package com.sunbreathingcode.ride_hailing_service.model;

public enum TripStatus {
    REQUESTED, MATCHED, DRIVER_ARRIVED, IN_PROGRESS, COMPLETED, CANCELLED;

    // The whole state machine in one place. No 'default' on purpose:
    // if you add a new status, the compiler forces you to decide its moves.
    public boolean canMoveTo(TripStatus target) {
        return switch (this) {
            case REQUESTED -> target == MATCHED || target == CANCELLED;
            case MATCHED -> target == DRIVER_ARRIVED || target == CANCELLED;
            case DRIVER_ARRIVED -> target == IN_PROGRESS || target == CANCELLED;
            case IN_PROGRESS -> target == COMPLETED;
            case COMPLETED, CANCELLED -> false;
        };
    }
}
