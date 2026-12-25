package com.sunbreathingcode.ride_hailing_service.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@AutoConfigureMockMvc // lets us call controllers in-memory, with no real HTTP port
class DriverLocationControllerTest extends AbstractRedisIntegrationTest {

    @Autowired private MockMvc mockMvc;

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
