package com.sunbreathingcode.ride_hailing_service;

import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import com.sunbreathingcode.ride_hailing_service.service.DriverSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Base class for every test that needs Spring plus real Postgres and Redis.
 * Containers start once per JVM and are shared. Each test starts with both stores empty.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.location.min-interval-ms=0") // rate limit off by default; DriverRateLimitTest turns it on
public abstract class AbstractIntegrationTest {

    // The rider is always here. driver-1 is about 60 m away, driver-far about 2.5 km.
    protected static final double PICKUP_LAT = 12.9716;
    protected static final double PICKUP_LNG = 77.5946;

    // No @Container / @Testcontainers on purpose. Those stop the containers after EACH test class,
    // but Spring caches the application context between classes, so a later class would talk to a dead container.
    // We start them once in the static block and let Testcontainers' Ryuk helper remove them when the JVM exits.
    @ServiceConnection // Spring Boot points the datasource (and Flyway) at this container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");

    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @Autowired protected MockMvc mockMvc;
    @Autowired protected StringRedisTemplate redis;
    @Autowired protected TripRepository tripRepository;

    @BeforeEach
    void cleanBothStores() {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        tripRepository.deleteAll();
    }

    protected ResultActions postLocation(String driverId, double lat, double lng) throws Exception {
        return mockMvc.perform(post("/drivers/" + driverId + "/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":" + lat + ",\"lng\":" + lng + "}"));
    }

    // Registers a driver position and checks that it was accepted (204).
    protected void driverAt(String driverId, double lat, double lng) throws Exception {
        postLocation(driverId, lat, lng).andExpect(status().isNoContent());
    }

    protected ResultActions requestTrip(String riderId) throws Exception {
        return mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"" + riderId + "\",\"pickupLat\":" + PICKUP_LAT + ",\"pickupLng\":" + PICKUP_LNG + "}"));
    }

    // One driver ("driver-1") near the rider, one trip that got that driver. Returns the trip id.
    protected UUID matchedTrip() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);
        requestTrip("rider-1").andExpect(jsonPath("$.status").value("MATCHED"));
        return tripRepository.findAll().get(0).getId();
    }

    protected ResultActions act(UUID tripId, String action) throws Exception {
        return mockMvc.perform(post("/trips/" + tripId + "/" + action));
    }

    protected boolean isBusy(String driverId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(DriverSearchService.BUSY_KEY, driverId));
    }
}
