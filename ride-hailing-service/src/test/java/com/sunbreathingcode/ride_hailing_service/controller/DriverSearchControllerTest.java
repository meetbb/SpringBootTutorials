package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.service.DriverLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
public class DriverSearchControllerTest extends AbstractRedisIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private DriverLocationService locationService;
    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void cleanRedis() {
        redis.delete(List.of(GEO_KEY, LAST_SEEN_KEY));
    }

    @Test
    void returnsNearbyDriversAsJson() throws Exception {
        locationService.updateLocation("driver-1", 12.9726, 77.5946);

        mockMvc
                .perform(get("/drivers/nearby").param("lat", "12.9716").param("lng", "77.5946"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].driverId").value("driver-1"));
    }

    @Test
    void radiusAboveMaximumReturns400() throws Exception {
        mockMvc
                .perform(get("/drivers/nearby")
                        .param("lat", "12.9716")
                        .param("lng", "77.5946")
                        .param("radiusKm", "500"))
                .andExpect(status().isBadRequest());
    }
}
