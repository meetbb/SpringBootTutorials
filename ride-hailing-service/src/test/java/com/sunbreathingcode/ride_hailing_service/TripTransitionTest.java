package com.sunbreathingcode.ride_hailing_service;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class TripTransitionTest extends AbstractIntegrationTest {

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
