package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = "app.location.min-interval-ms=500")
@AutoConfigureMockMvc
public class DriverRateLimitTest extends AbstractRedisIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void cleanRedis() {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
    }

    private ResultActions send(String driverId, double lat) throws Exception {
        return mockMvc.perform(post("/drivers/" + driverId + "/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":" + lat + ",\"lng\":77.5946}"));
    }

    @Test
    void secondUpdateInsideTheIntervalGets429() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        send("d1", 12.9716).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "1"));
    }

    @Test
    void theLimitIsPerDriver() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        send("d2", 12.9716).andExpect(status().isNoContent()); // a different driver is not affected
    }

    @Test
    void rejectedUpdateDoesNotMoveTheDriver() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        send("d1", 12.9900).andExpect(status().isTooManyRequests());

        double storedLat = redis.opsForGeo().position(GEO_KEY, "d1").get(0).getY();
        assertThat(storedLat).isCloseTo(12.9716, within(0.0001)); // still the first position
    }

    @Test
    void driverMayUpdateAgainAfterTheInterval() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        // The key expires on REDIS's clock, which MutableClock cannot move: one real wait is unavoidable.
        Thread.sleep(600);
        send("d1", 12.9716).andExpect(status().isNoContent());
    }
}
