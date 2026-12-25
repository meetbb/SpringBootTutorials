package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
public class TripControllerTest extends AbstractRedisIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private TripRepository tripRepository;

    @BeforeEach
    void cleanBothStores() {
        // Containers are shared by all tests in the class, so start each test empty.
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        tripRepository.deleteAll();
    }

    private void driverAt(String driverId, double lat, double lng) throws Exception {
        mockMvc
                .perform(post("/drivers/" + driverId + "/location")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":" + lat + ",\"lng\":" + lng + "}"))
                .andExpect(status().isNoContent());
    }

    // The rider is always at 12.9716, 77.5946
    private ResultActions requestTrip(String riderId) throws Exception {
        return mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"" + riderId + "\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}"));
    }

    @Test
    void noDriverNearbyLeavesTripRequested() throws Exception {
        requestTrip("rider-1").andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("REQUESTED"));
    }

    @Test
    void nearestDriverIsMatched() throws Exception {
        driverAt("driver-far", 12.9900, 77.6100);  // about 2.5 km away
        driverAt("driver-near", 12.9720, 77.5950); // about 60 m away

        requestTrip("rider-1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("MATCHED"))
                .andExpect(jsonPath("$.driverId").value("driver-near"));
    }

    @Test
    void sameDriverIsNeverGivenToTwoTrips() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);

        requestTrip("rider-1").andExpect(jsonPath("$.status").value("MATCHED"));
        requestTrip("rider-2").andExpect(jsonPath("$.status").value("REQUESTED"));
    }
}
