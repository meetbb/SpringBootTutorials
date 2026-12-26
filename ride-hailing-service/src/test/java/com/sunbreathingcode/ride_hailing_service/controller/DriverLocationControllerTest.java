package com.sunbreathingcode.ride_hailing_service.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class DriverLocationControllerTest extends AbstractIntegrationTest {

    private ResultActions sendLocation(String json) throws Exception {
        return mockMvc.perform(post("/drivers/driver-1/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    @Test
    void validLocationReturns204() throws Exception {
        sendLocation("{\"lat\":12.9716,\"lng\":77.5946}").andExpect(status().isNoContent());
    }

    @Test
    void latitudeOutOfRangeReturns400() throws Exception {
        sendLocation("{\"lat\":200,\"lng\":77.5946}").andExpect(status().isBadRequest());
    }

    @Test
    void latitudeBeyondRedisLimitReturns400() throws Exception {
        sendLocation("{\"lat\":89,\"lng\":77.5946}").andExpect(status().isBadRequest());
    }

    @Test
    void missingLongitudeReturns400() throws Exception {
        sendLocation("{\"lat\":12.9716}").andExpect(status().isBadRequest());
    }
}
