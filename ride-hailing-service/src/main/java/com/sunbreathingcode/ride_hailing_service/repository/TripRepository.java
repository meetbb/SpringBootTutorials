package com.sunbreathingcode.ride_hailing_service.repository;

import com.sunbreathingcode.ride_hailing_service.dto.TripSummary;
import com.sunbreathingcode.ride_hailing_service.model.Trip;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface TripRepository extends JpaRepository<Trip, UUID> {

    // Newest trips first. "select new" builds the small record straight from 3 columns.
    @Query("""
            select new com.sunbreathingcode.ride_hailing_service.dto.TripSummary(t.id, t.status, t.requestedAt)
            from Trip t
            where t.riderId = :riderId
            order by t.requestedAt desc, t.id desc
            """)
    List<TripSummary> firstPage(String riderId, Limit limit);

    // (a, b) < (x, y) is a row comparison: "strictly after this row in sort order".
    // Postgres answers it with one range on the index trip_rider_requested_idx.
    @Query("""
            select new com.sunbreathingcode.ride_hailing_service.dto.TripSummary(t.id, t.status, t.requestedAt)
            from Trip t
            where t.riderId = :riderId
              and (t.requestedAt, t.id) < (:beforeAt, :beforeId)
            order by t.requestedAt desc, t.id desc
            """)
    List<TripSummary> nextPage(String riderId, Instant beforeAt, UUID beforeId, Limit limit);
}
