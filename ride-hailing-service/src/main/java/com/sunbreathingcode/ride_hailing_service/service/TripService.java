package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import com.sunbreathingcode.ride_hailing_service.exception.TripNotFoundException;
import com.sunbreathingcode.ride_hailing_service.model.Trip;
import com.sunbreathingcode.ride_hailing_service.model.TripStatus;
import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TripService {

    private static final double SEARCH_RADIUS_KM = 5;
    private static final int CANDIDATES = 5;

    private final TripRepository tripRepository;
    private final DriverSearchService driverSearchService;
    private final DriverClaimService driverClaimService;
    private final Clock clock;

    // Deliberately NOT @Transactional: see "Design decisions".
    public Trip requestTrip(String riderId, double pickupLat, double pickupLng) {
        // 1. Save first. Even if no driver is found, the rider's request exists.
        Trip trip = tripRepository.save(new Trip(riderId, pickupLat, pickupLng, clock.instant()));

        // 2. Try the nearest drivers in order. The first successful claim wins.
        String driverId = claimNearestDriver(pickupLat, pickupLng);
        if (driverId == null) {
            return trip;
        }

        // 3. Second write. If it fails, undo the Redis claim so the driver is not stuck busy.
        trip.matchWith(driverId, clock.instant());
        try {
            return tripRepository.save(trip);
        } catch (RuntimeException e) {
            driverClaimService.release(driverId);
            throw e;
        }
    }

    private String claimNearestDriver(double lat, double lng) {
        // findNearest already skips stale and busy drivers. Another request may claim one of
        // them right after the search, so tryClaim is the real decision, not the search.
        for (NearbyDriverResponse candidate : driverSearchService.findNearest(lat, lng, SEARCH_RADIUS_KM, CANDIDATES)) {
            if (driverClaimService.tryClaim(candidate.driverId())) {
                return candidate.driverId();
            }
        }
        return null;
    }

    public Trip transition(UUID tripId, TripStatus target) {
        Trip trip = tripRepository.findById(tripId).orElseThrow(() -> new TripNotFoundException(tripId));

        // Retry of a call that already worked: same answer, no change, no version bump.
        if (trip.getStatus() == target) {
            return trip;
        }

        trip.transitionTo(target, clock.instant());
        Trip saved = tripRepository.save(trip);

        // Save first, release second: if release fails we waste a driver, we never double-book one.
        boolean tripEnded = target == TripStatus.COMPLETED || target == TripStatus.CANCELLED;
        if (tripEnded && saved.getDriverId() != null) {
            driverClaimService.release(saved.getDriverId());
        }
        return saved;
    }
}
