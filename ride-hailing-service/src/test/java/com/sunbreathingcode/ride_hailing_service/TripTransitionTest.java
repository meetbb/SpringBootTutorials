package com.sunbreathingcode.ride_hailing_service;

import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import com.sunbreathingcode.ride_hailing_service.service.DriverSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
public class TripTransitionTest extends AbstractRedisIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired private StringRedisTemplate redis;
    @Autowired private TripRepository tripRepository;

    @BeforeEach
    void cleanBothStores() {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        tripRepository.deleteAll();
    }

    // Creates one driver and one MATCHED trip, and returns the trip id.
    private UUID matchedTrip() throws Exception {
        mockMvc.perform(post("/drivers/driver-1/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":12.9720,\"lng\":77.5950}")).andExpect(status().isNoContent());
        mockMvc.perform(post("/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riderId\":\"rider-1\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}"))
                .andExpect(jsonPath("$.status").value("MATCHED"));
        return tripRepository.findAll().get(0).getId();
    }

    private ResultActions act(UUID id, String action) throws Exception {
        return mockMvc.perform(post("/trips/" + id + "/" + action));
    }

    private boolean isBusy(String driverId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(DriverSearchService.BUSY_KEY, driverId));
    }

    @Test
    void fullLifecycleFreesTheDriverAtTheEnd() throws Exception {
        UUID id = matchedTrip();
        act(id, "arrive").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRIVER_ARRIVED"));
        act(id, "start").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        assertThat(isBusy("driver-1")).isTrue(); // still busy during the ride
        act(id, "complete").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
        assertThat(isBusy("driver-1")).isFalse();
    }

    @Test
    void skippingAStepReturns409() throws Exception {
        UUID id = matchedTrip();
        act(id, "complete").andExpect(status().isConflict()); // MATCHED -> COMPLETED is not allowed
    }

    @Test
    void retryingTheSameActionIsSafe() throws Exception {
        UUID id = matchedTrip();
        act(id, "arrive").andExpect(status().isOk());
        act(id, "arrive").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRIVER_ARRIVED"));
    }

    @Test
    void cancelFreesTheDriver() throws Exception {
        UUID id = matchedTrip();
        act(id, "cancel").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(isBusy("driver-1")).isFalse();
    }

    @Test
    void cannotCancelACompletedTrip() throws Exception {
        UUID id = matchedTrip();
        act(id, "arrive");
        act(id, "start");
        act(id, "complete");
        act(id, "cancel").andExpect(status().isConflict());
    }

    @Test
    void unknownTripReturns404() throws Exception {
        act(UUID.randomUUID(), "arrive").andExpect(status().isNotFound());
    }
}
