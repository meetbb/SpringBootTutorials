package com.sunbreathingcode.ride_hailing_service;

import com.sunbreathingcode.ride_hailing_service.model.Trip;
import com.sunbreathingcode.ride_hailing_service.model.TripStatus;
import com.sunbreathingcode.ride_hailing_service.service.DriverSearchService;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end tests: real HTTP layer (MockMvc), real Postgres, real Redis. The three things unit tests cannot prove:
 * the whole life of a trip, two requests racing for one driver, and a driver who stopped sending updates.
 */
@Import(TestClockConfig.class) // a Clock we can move, so the 30 second rule needs no Thread.sleep
class TripFlowIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MutableClock clock;

    // ---------- 1. full trip lifecycle over HTTP ----------

    @Test
    void fullTripLifecycleOverHttp() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);
        assertNearbyDrivers(1); // the driver is visible and free

        requestTrip("rider-1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("MATCHED"))
                .andExpect(jsonPath("$.driverId").value("driver-1"));
        UUID tripId = tripRepository.findAll().get(0).getId();
        assertNearbyDrivers(0); // matched, so hidden from search

        act(tripId, "arrive").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRIVER_ARRIVED"));
        act(tripId, "start").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        assertNearbyDrivers(0); // still on a trip
        act(tripId, "complete").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));

        assertNearbyDrivers(1); // freed: matchable again
        act(tripId, "complete").andExpect(status().isOk());    // a retry is safe
        act(tripId, "cancel").andExpect(status().isConflict()); // a finished trip cannot be cancelled
    }

    private void assertNearbyDrivers(int expected) throws Exception {
        mockMvc.perform(get("/drivers/nearby").param("lat", String.valueOf(PICKUP_LAT)).param("lng", String.valueOf(PICKUP_LNG)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(expected));
    }

    // ---------- 2. stale driver (time controlled by MutableClock) ----------

    @Test
    void driverSeen29SecondsAgoIsStillMatched() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);
        clock.advance(Duration.ofSeconds(29));

        requestTrip("rider-1").andExpect(jsonPath("$.status").value("MATCHED"));
    }

    @Test
    void driverSeen30SecondsAgoIsStaleAndNeverMatched() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);
        clock.advance(Duration.ofSeconds(30)); // exactly the limit counts as stale

        requestTrip("rider-1").andExpect(jsonPath("$.status").value("REQUESTED"));
        assertThat(isBusy("driver-1")).isFalse(); // a stale driver was never claimed
    }

    @Test
    void staleDriverIsMatchableAgainAfterANewUpdate() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);
        clock.advance(Duration.ofSeconds(45));
        requestTrip("rider-1").andExpect(jsonPath("$.status").value("REQUESTED"));

        driverAt("driver-1", 12.9720, 77.5950); // the app is back: lastSeen is fresh again
        requestTrip("rider-2").andExpect(jsonPath("$.status").value("MATCHED"));
    }

    // ---------- 3. concurrency: no double assignment ----------

    // Repeated, because a race that works once may still be broken.
    @RepeatedTest(5)
    void tenRidersRaceForOneDriverAndExactlyOneWins() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);

        List<Integer> httpStatuses = requestTripsAtTheSameTime(10);

        assertThat(httpStatuses).containsOnly(201); // nobody gets an error, just different outcomes
        List<Trip> trips = tripRepository.findAll();
        assertThat(trips).hasSize(10);
        assertThat(trips.stream().filter(t -> t.getStatus() == TripStatus.MATCHED)).hasSize(1);
        assertThat(trips.stream().filter(t -> t.getStatus() == TripStatus.REQUESTED)).hasSize(9);
        assertThat(redis.opsForSet().members(DriverSearchService.BUSY_KEY)).containsExactly("driver-1");
    }

    @Test
    void tenRidersAndThreeDriversMatchExactlyThreeWithDistinctDrivers() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);
        driverAt("driver-2", 12.9722, 77.5952);
        driverAt("driver-3", 12.9724, 77.5954);

        requestTripsAtTheSameTime(10);

        List<Trip> matched = tripRepository.findAll().stream().filter(t -> t.getStatus() == TripStatus.MATCHED).toList();
        Set<String> drivers = matched.stream().map(Trip::getDriverId).collect(Collectors.toSet());
        assertThat(matched).hasSize(3);
        assertThat(drivers).containsExactlyInAnyOrder("driver-1", "driver-2", "driver-3"); // nobody was given twice
        assertThat(redis.opsForSet().members(DriverSearchService.BUSY_KEY)).hasSize(3);
    }

    // All threads wait at a starting gate, then fire together, so the requests really overlap.
    private List<Integer> requestTripsAtTheSameTime(int riders) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(riders);
        CountDownLatch allReady = new CountDownLatch(riders);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < riders; i++) {
                String riderId = "rider-" + i;
                futures.add(pool.submit(() -> {
                    allReady.countDown();
                    go.await();
                    return requestTrip(riderId).andReturn().getResponse().getStatus();
                }));
            }
            allReady.await();
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(15, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            pool.shutdownNow();
        }
    }
}
