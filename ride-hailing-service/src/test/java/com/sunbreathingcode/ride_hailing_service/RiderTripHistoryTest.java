package com.sunbreathingcode.ride_hailing_service;

import com.sunbreathingcode.ride_hailing_service.dto.TripPage;
import com.sunbreathingcode.ride_hailing_service.model.Trip;
import com.sunbreathingcode.ride_hailing_service.service.RiderTripService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RiderTripHistoryTest extends AbstractIntegrationTest {

    @Autowired RiderTripService service;
    @Autowired JdbcTemplate jdbc;

    @Test
    void cursorWalksEveryTripOnceEvenWithEqualTimestamps() {
        Instant same = Instant.parse("2026-01-01T10:00:00Z");
        for (int i = 0; i < 5; i++) {
            // 3 trips share one timestamp: the id tie-break must keep them apart
            Instant at = (i < 3) ? same : same.plusSeconds(i);
            tripRepository.save(new Trip("r1", 1.0, 1.0, at));
        }
        tripRepository.save(new Trip("someone-else", 1.0, 1.0, same)); // must never appear

        List<UUID> seen = new ArrayList<>();
        TripPage page = service.history("r1", null, null, 2);
        int pages = 1;
        while (true) {
            page.trips().forEach(t -> seen.add(t.id()));
            if (page.nextBeforeAt() == null) break;
            page = service.history("r1", page.nextBeforeAt(), page.nextBeforeId(), 2);
            pages++;
        }
        assertThat(seen).hasSize(5).doesNotHaveDuplicates();
        assertThat(pages).isEqualTo(3); // 2 + 2 + 1
    }

    @Test
    void newestTripComesFirst() {
        Instant base = Instant.parse("2026-01-01T10:00:00Z");
        tripRepository.save(new Trip("r1", 1.0, 1.0, base));
        Trip newest = tripRepository.save(new Trip("r1", 1.0, 1.0, base.plusSeconds(60)));

        TripPage page = service.history("r1", null, null, 20);

        assertThat(page.trips().get(0).id()).isEqualTo(newest.getId());
        assertThat(page.nextBeforeAt()).isNull(); // short page: no next page
    }

    @Test
    void httpEndpointReturnsPageAndRejectsHalfACursor() throws Exception {
        tripRepository.save(new Trip("r1", 1.0, 1.0, Instant.parse("2026-01-01T10:00:00Z")));

        mockMvc.perform(get("/riders/r1/trips?limit=5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trips.length()").value(1))
                .andExpect(jsonPath("$.trips[0].status").value("REQUESTED"));

        mockMvc.perform(get("/riders/r1/trips?beforeAt=2026-01-02T00:00:00Z"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void migrationCreatedTheHistoryIndex() {
        Integer count = jdbc.queryForObject(
                "select count(*) from pg_indexes where indexname = 'trip_rider_requested_idx'", Integer.class);
        assertThat(count).isEqualTo(1);
    }
}
