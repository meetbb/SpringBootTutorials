package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class TripControllerTest extends AbstractIntegrationTest {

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

    @Test
    void invalidRequestReturns400() throws Exception {
        mockMvc.perform(post("/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pickupLat\":12.9716,\"pickupLng\":77.5946}")) // riderId missing
                .andExpect(status().isBadRequest());
    }
}
