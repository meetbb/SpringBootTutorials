package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.dto.TripPage;
import com.sunbreathingcode.ride_hailing_service.dto.TripSummary;
import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class RiderTripService {

    private static final int MAX_LIMIT = 100; // never let a client ask for a million rows

    private final TripRepository tripRepository;

    @Transactional(readOnly = true) // a pure read: no flush, no dirty checking
    public TripPage history(String riderId, Instant beforeAt, UUID beforeId, int limit) {
        if ((beforeAt == null) != (beforeId == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "beforeAt and beforeId go together");
        }
        int size = Math.min(Math.max(limit, 1), MAX_LIMIT);
        List<TripSummary> rows = (beforeAt == null)
                ? tripRepository.firstPage(riderId, Limit.of(size))
                : tripRepository.nextPage(riderId, beforeAt, beforeId, Limit.of(size));

        // A full page means there may be more. A short page means we reached the end.
        if (rows.size() < size) {
            return new TripPage(rows, null, null);
        }
        TripSummary last = rows.get(rows.size() - 1);
        return new TripPage(rows, last.requestedAt(), last.id());
    }
}
