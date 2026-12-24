package com.sunbreathingcode.ride_hailing_service;

import com.sunbreathingcode.ride_hailing_service.service.DriverLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.util.List;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

public class DriverLocationServiceTest extends AbstractRedisIntegrationTest {

    @Autowired
    private DriverLocationService service;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private Clock clock;

    @BeforeEach
    void cleanRedis() {
        redis.delete(List.of(GEO_KEY, LAST_SEEN_KEY));
    }

    @Test
    void storesPositionAndLastSeen() {
        service.updateLocation("driver-1", 12.9716, 77.5946);

        Point stored = redis.opsForGeo().position(GEO_KEY, "driver-1").get(0);

        assertThat(stored.getX()).isCloseTo(77.5946, within(0.0001));
        assertThat(stored.getY()).isCloseTo(12.9716, within(0.0001));

        long lastSeen = Long.parseLong((String) redis.opsForHash().get(LAST_SEEN_KEY, "driver-1"));
        assertThat(lastSeen).isCloseTo(clock.millis(), within(5_000L));
    }

    @Test
    void secondUpdateMovesTheDriverInsteadOfAddingAnother() {
        service.updateLocation("driver-1", 12.9716, 77.5946);
        service.updateLocation("driver-1", 12.9352, 77.6101);

        assertThat(redis.opsForZSet().size(GEO_KEY)).isEqualTo(1L);
        Point stored = redis.opsForGeo().position(GEO_KEY, "driver-1").get(0);
        assertThat(stored.getY()).isCloseTo(12.9352, within(0.0001));
    }
}
