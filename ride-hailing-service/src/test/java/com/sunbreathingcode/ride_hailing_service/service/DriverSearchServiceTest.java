package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.MutableClock;
import com.sunbreathingcode.ride_hailing_service.TestClockConfig;
import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverSearchService.BUSY_KEY;
import static org.assertj.core.api.Assertions.assertThat;

@Import(TestClockConfig.class)
public class DriverSearchServiceTest extends AbstractRedisIntegrationTest {

    // The search point. 0.001 degrees of latitude is about 111 metres.
    private static final double LAT = 12.9716;
    private static final double LNG = 77.5946;

    @Autowired
    private DriverLocationService locationService;
    @Autowired
    private DriverSearchService searchService;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private MutableClock clock;

    @BeforeEach
    void cleanRedis() {
        redis.delete(List.of(GEO_KEY, LAST_SEEN_KEY, BUSY_KEY));
    }

    // Puts a driver north of the search point. Offsets: 0.001 = 111 m, 0.01 = 1.1 km, 0.05 = 5.6 km.
    private void driverAt(String id, double latOffset) {
        locationService.updateLocation(id, LAT + latOffset, LNG);
    }

    private List<String> idsFound(double radiusKm, int limit) {
        return searchService
                .findNearest(LAT, LNG, radiusKm, limit)
                .stream()
                .map(NearbyDriverResponse::driverId)
                .toList();
    }

    @Test
    void returnsNearestFirst() {
        driverAt("far", 0.05);
        driverAt("near", 0.001);
        driverAt("mid", 0.01);

        assertThat(idsFound(10, 5)).containsExactly("near", "mid", "far");
    }

    @Test
    void ignoresDriversOutsideTheRadius() {
        driverAt("near", 0.001);
        driverAt("mid", 0.01);
        driverAt("far", 0.05); // 5.6 km

        assertThat(idsFound(3, 5)).containsExactly("near", "mid");
    }

    @Test
    void returnsAtMostLimit() {
        driverAt("near", 0.001);
        driverAt("mid", 0.01);
        driverAt("far", 0.05);

        assertThat(idsFound(10, 2)).containsExactly("near", "mid");
    }

    @Test
    void skipsStaleDrivers() {
        driverAt("old", 0.0005);                 // seen at 10:00:00
        clock.advance(Duration.ofSeconds(31));   // now 10:00:31, "old" is 31 s old
        driverAt("fresh", 0.001);                // seen just now

        assertThat(idsFound(10, 5)).containsExactly("fresh");
    }

    @Test
    void keepsDriverSeenJustUnder30Seconds() {
        driverAt("d1", 0.001);
        clock.advance(Duration.ofSeconds(29));

        assertThat(idsFound(10, 5)).containsExactly("d1");
    }

    @Test
    void skipsBusyDrivers() {
        driverAt("busy-driver", 0.001);
        driverAt("free-driver", 0.01);
        redis.opsForSet().add(BUSY_KEY, "busy-driver");

        assertThat(idsFound(10, 5)).containsExactly("free-driver");
    }

    @Test
    void treatsDriverWithoutLastSeenAsStale() {
        driverAt("ghost", 0.001);
        redis.opsForHash().delete(LAST_SEEN_KEY, "ghost"); // simulates a half-written update

        assertThat(idsFound(10, 5)).isEmpty();
    }
}
