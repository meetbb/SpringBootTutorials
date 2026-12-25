package com.sunbreathingcode.ride_hailing_service.model;

import com.sunbreathingcode.ride_hailing_service.exception.InvalidTripTransitionException;
import jakarta.persistence.*;
import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "trip")
public class Trip {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Getter
    private UUID id;

    @Column(name = "rider_id", nullable = false)
    @Getter
    private String riderId;

    @Column(name = "driver_id")
    @Getter
    private String driverId;

    @Enumerated(EnumType.STRING) // store "MATCHED", not 1. Reordering the enum later can't corrupt data.
    @Column(nullable = false)
    @Getter
    private TripStatus status;

    @Column(name = "pickup_lat", nullable = false)
    @Getter
    private double pickupLat;

    @Column(name = "pickup_lng", nullable = false)
    @Getter
    private double pickupLng;

    @Column(name = "requested_at", nullable = false)
    @Getter
    private Instant requestedAt;

    @Column(name = "updated_at", nullable = false)
    @Getter
    private Instant updatedAt;

    @Version
    private Long version;

    protected Trip() {
        // JPA needs a no-argument constructor to build objects from rows
    }

    public Trip(String riderId, double pickupLat, double pickupLng, Instant now) {
        this.riderId = riderId;
        this.pickupLat = pickupLat;
        this.pickupLng = pickupLng;
        this.status = TripStatus.REQUESTED;
        this.requestedAt = now;
        this.updatedAt = now;
    }

    public void matchWith(String driverId, Instant now) {
        transitionTo(TripStatus.MATCHED, now);
        this.driverId = driverId;
    }

    public void transitionTo(TripStatus target, Instant now) {
        if (!status.canMoveTo(target)) {
            throw new InvalidTripTransitionException(status, target);
        }
        this.status = target;
        this.updatedAt = now;
    }
}
