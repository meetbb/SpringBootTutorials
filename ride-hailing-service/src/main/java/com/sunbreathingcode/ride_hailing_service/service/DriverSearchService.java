package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;

@Service
@RequiredArgsConstructor
public class DriverSearchService {

    public static final String BUSY_KEY = "drivers:busy";
    private static final Duration STALE_AFTER = Duration.ofSeconds(30);
    private static final int OVERFETCH_FACTOR = 5;

    private final StringRedisTemplate redis;
    private final Clock clock;

    public List<NearbyDriverResponse> findNearest(double lat, double lng, double radiusKm, int limit) {
        // Round trip 1: the closest drivers inside the radius, nearest first, with their distance.
        GeoResults<GeoLocation<String>> found = redis
                .opsForGeo()
                .search(GEO_KEY, GeoReference.fromCoordinate(new Point(lng, lat)), new Distance(radiusKm, Metrics.KILOMETERS), GeoSearchCommandArgs
                        .newGeoSearchArgs()
                        .includeDistance()
                        .sortAscending()
                        .limit((long) limit * OVERFETCH_FACTOR));

        if (found == null || found.getContent().isEmpty()) {
            return List.of();
        }
        List<GeoResult<GeoLocation<String>>> hits = found.getContent();

        List<Object> ids = new ArrayList<>();
        for (GeoResult<GeoLocation<String>> hit : hits) {
            ids.add(hit.getContent().getName());
        }

        // Round trips 2 and 3: lastSeen and busy flag for ALL candidates at once.
        List<Object> lastSeen = redis.opsForHash().multiGet(LAST_SEEN_KEY, ids);
        Map<Object, Boolean> busy = redis.opsForSet().isMember(BUSY_KEY, ids.toArray());

        // Keep the order (nearest first), skip stale and busy drivers, stop at 'limit'.
        List<NearbyDriverResponse> result = new ArrayList<>();
        for (int i = 0; i < hits.size() && result.size() < limit; i++) {
            String driverId = hits.get(i).getContent().getName();
            boolean isBusy = Boolean.TRUE.equals(busy.get(driverId));
            if (isStale(lastSeen.get(i)) || isBusy) {
                continue;
            }
            result.add(new NearbyDriverResponse(driverId, hits.get(i).getDistance().getValue()));
        }
        return result;
    }

    private boolean isStale(Object lastSeenMillis) {
        if (lastSeenMillis == null) {
            return true; // no timestamp = we cannot prove the driver is alive
        }
        Instant lastSeen = Instant.ofEpochMilli(Long.parseLong((String) lastSeenMillis));
        Duration age = Duration.between(lastSeen, clock.instant());
        return age.compareTo(STALE_AFTER) >= 0;
    }
}
