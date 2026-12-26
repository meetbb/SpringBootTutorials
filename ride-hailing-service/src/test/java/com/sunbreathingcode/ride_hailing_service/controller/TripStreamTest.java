package com.sunbreathingcode.ride_hailing_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

class TripStreamTest extends AbstractIntegrationTest {

    // Pushes are written by a sender thread (checkpoint 9), so the text arrives a moment later.
    // Poll for up to 3 seconds instead of sleeping a fixed time.
    static String awaitContent(MvcResult stream, String... fragments) throws Exception {
        String content = "";
        for (int i = 0; i < 60; i++) {
            content = stream.getResponse().getContentAsString();
            boolean allPresent = true;
            for (String fragment : fragments) {
                allPresent &= content.contains(fragment);
            }
            if (allPresent) {
                return content;
            }
            Thread.sleep(50);
        }
        return content; // the caller's assertion fails with the real content in the message
    }

    @Test
    void riderReceivesTheDriversNextLocation() throws Exception {
        UUID tripId = matchedTrip();

        // The request does not finish: "async started" means the connection is open and waiting.
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        driverAt("driver-1", 12.9800, 77.6000); // the driver moves

        assertThat(awaitContent(stream, "location", "12.98")).contains("location").contains("12.98");
    }

    @Test
    void streamEndsWhenTheTripCompletes() throws Exception {
        UUID tripId = matchedTrip();
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        act(tripId, "arrive").andExpect(status().isOk());
        act(tripId, "start").andExpect(status().isOk());
        act(tripId, "complete").andExpect(status().isOk());

        assertThat(awaitContent(stream, "trip-ended", "COMPLETED")).contains("trip-ended").contains("COMPLETED");
    }

    @Test
    void tripWithoutADriverCannotBeStreamed() throws Exception {
        // No driver is registered, so the trip stays REQUESTED.
        requestTrip("rider-1");
        UUID tripId = tripRepository.findAll().get(0).getId();

        mockMvc.perform(get("/trips/" + tripId + "/stream")).andExpect(status().isConflict());
    }

    @Test
    void unknownTripReturns404() throws Exception {
        mockMvc.perform(get("/trips/" + UUID.randomUUID() + "/stream")).andExpect(status().isNotFound());
    }
}
