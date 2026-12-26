package com.sunbreathingcode.ride_hailing_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import com.sunbreathingcode.ride_hailing_service.AbstractIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.ManualExecutor;
import com.sunbreathingcode.ride_hailing_service.realtime.TripStreamRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

// Replaces the registry with one whose sender thread only runs when the test says so.
// That is a "stuck" rider connection, and it makes the latest-wins rule testable without sleeping.
@Import(TripStreamBackpressureTest.StuckSenderConfig.class)
class TripStreamBackpressureTest extends AbstractIntegrationTest {

    static final ManualExecutor SENDER = new ManualExecutor();

    @TestConfiguration
    static class StuckSenderConfig {
        @Bean
        @Primary
        TripStreamRegistry stuckRegistry() {
            return new TripStreamRegistry(SENDER);
        }
    }

    @BeforeEach
    void forgetOldTasks() {
        SENDER.clear();
    }

    @Test
    void stuckRiderGetsOnlyTheNewestPosition() throws Exception {
        UUID tripId = matchedTrip();
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        // Five driver updates while the sender is "stuck". Each POST must return at once.
        for (double lat : new double[]{12.981, 12.982, 12.983, 12.984, 12.985}) {
            driverAt("driver-1", lat, 77.6000);
        }

        assertThat(SENDER.pending()).isEqualTo(1); // one sender task, not five
        assertThat(stream.getResponse().getContentAsString()).doesNotContain("location"); // nothing written yet

        SENDER.runAll(); // the sender wakes up

        String body = stream.getResponse().getContentAsString();
        assertThat(body).contains("12.985");
        assertThat(body).doesNotContain("12.981").doesNotContain("12.982").doesNotContain("12.983").doesNotContain("12.984");
    }

    @Test
    void tripEndedIsSentAfterThePendingPosition() throws Exception {
        UUID tripId = matchedTrip();
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        driverAt("driver-1", 12.990, 77.6000);
        act(tripId, "arrive");
        act(tripId, "start");
        act(tripId, "complete");
        SENDER.runAll();

        String body = stream.getResponse().getContentAsString();
        assertThat(body).contains("12.99").contains("trip-ended").contains("COMPLETED");
        assertThat(body.indexOf("location")).isLessThan(body.indexOf("trip-ended")); // order is kept
    }
}
