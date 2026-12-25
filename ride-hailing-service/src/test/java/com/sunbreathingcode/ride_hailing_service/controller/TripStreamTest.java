package com.sunbreathingcode.ride_hailing_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

@AutoConfigureMockMvc
class TripStreamTest extends AbstractRedisIntegrationTest {

    @Autowired private MockMvc mockMvc;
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

    private void driverAt(double lat, double lng) throws Exception {
        mockMvc.perform(post("/drivers/driver-1/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":" + lat + ",\"lng\":" + lng + "}")).andExpect(status().isNoContent());
    }

    private UUID matchedTrip() throws Exception {
        driverAt(12.9720, 77.5950);
        mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"rider-1\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}")
        ).andExpect(status().isCreated());
        return tripRepository.findAll().get(0).getId();
    }

    @Test
    void riderReceivesTheDriversNextLocation() throws Exception {
        UUID tripId = matchedTrip();

        // The request does not finish: "async started" means the connection is open and waiting.
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        driverAt(12.9800, 77.6000); // the driver moves

        // The push is written on the same thread as the driver's POST, so it is already there.
        assertThat(stream.getResponse().getContentAsString()).contains("location").contains("12.98");
    }

    @Test
    void streamEndsWhenTheTripCompletes() throws Exception {
        UUID tripId = matchedTrip();
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        mockMvc.perform(post("/trips/" + tripId + "/arrive")).andExpect(status().isOk());
        mockMvc.perform(post("/trips/" + tripId + "/start")).andExpect(status().isOk());
        mockMvc.perform(post("/trips/" + tripId + "/complete")).andExpect(status().isOk());

        assertThat(stream.getResponse().getContentAsString()).contains("trip-ended").contains("COMPLETED");
    }

    @Test
    void tripWithoutADriverCannotBeStreamed() throws Exception {
        // No driver is registered, so the trip stays REQUESTED.
        mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"rider-1\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}"));
        UUID tripId = tripRepository.findAll().get(0).getId();

        mockMvc.perform(get("/trips/" + tripId + "/stream")).andExpect(status().isConflict());
    }

    @Test
    void unknownTripReturns404() throws Exception {
        mockMvc.perform(get("/trips/" + UUID.randomUUID() + "/stream")).andExpect(status().isNotFound());
    }
}