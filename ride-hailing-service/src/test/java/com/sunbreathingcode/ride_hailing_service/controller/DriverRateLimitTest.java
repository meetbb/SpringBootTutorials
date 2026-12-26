package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Properties on a subclass override the "0" from the base class: here the limit is ON (500 ms).
@TestPropertySource(properties = "app.location.min-interval-ms=500")
public class DriverRateLimitTest extends AbstractIntegrationTest {

    @Test
    void secondUpdateInsideTheIntervalGets429() throws Exception {
        postLocation("d1", 12.9716, 77.5946).andExpect(status().isNoContent());
        postLocation("d1", 12.9716, 77.5946).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "1"));
    }

    @Test
    void theLimitIsPerDriver() throws Exception {
        postLocation("d1", 12.9716, 77.5946).andExpect(status().isNoContent());
        postLocation("d2", 12.9716, 77.5946).andExpect(status().isNoContent()); // a different driver is not affected
    }

    @Test
    void rejectedUpdateDoesNotMoveTheDriver() throws Exception {
        postLocation("d1", 12.9716, 77.5946).andExpect(status().isNoContent());
        postLocation("d1", 12.9900, 77.5946).andExpect(status().isTooManyRequests());

        double storedLat = redis.opsForGeo().position(GEO_KEY, "d1").get(0).getY();
        assertThat(storedLat).isCloseTo(12.9716, within(0.0001)); // still the first position
    }

    @Test
    void driverMayUpdateAgainAfterTheInterval() throws Exception {
        postLocation("d1", 12.9716, 77.5946).andExpect(status().isNoContent());
        // The key expires on REDIS's clock, which MutableClock cannot move: one real wait is unavoidable.
        Thread.sleep(600);
        postLocation("d1", 12.9716, 77.5946).andExpect(status().isNoContent());
    }
}
