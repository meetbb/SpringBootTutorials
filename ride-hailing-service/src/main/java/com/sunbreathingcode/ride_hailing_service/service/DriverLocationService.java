package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.realtime.TripStreamRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;

@Service
@RequiredArgsConstructor
public class DriverLocationService {

    public static final String GEO_KEY = "drivers:geo";
    public static final String LAST_SEEN_KEY = "drivers:lastSeen";

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final TripStreamRegistry tripStreams;
    private final DriverUpdateRateLimiter rateLimiter;

    public void updateLocation(String driverId, double lat, double lng) {
        rateLimiter.checkAllowed(driverId);
        // Point(x, y): x is LONGITUDE, y is LATITUDE. Redis wants longitude first.
        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), driverId);
        // Server time, not phone time. Checkpoint 3 compares this with the Clock to detect stale drivers.
        redis.opsForHash().put(LAST_SEEN_KEY, driverId, String.valueOf(clock.millis()));
        tripStreams.pushLocation(driverId, lat, lng);
    }
}
