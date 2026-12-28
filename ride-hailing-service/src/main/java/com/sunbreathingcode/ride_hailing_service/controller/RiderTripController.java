package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.dto.TripPage;
import com.sunbreathingcode.ride_hailing_service.service.RiderTripService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/riders")
@RequiredArgsConstructor
public class RiderTripController {

    private final RiderTripService riderTripService;

    @GetMapping("/{riderId}/trips")
    public TripPage history(@PathVariable String riderId,
                            @RequestParam(required = false) Instant beforeAt,
                            @RequestParam(required = false) UUID beforeId,
                            @RequestParam(defaultValue = "20") int limit) {
        return riderTripService.history(riderId, beforeAt, beforeId, limit);
    }
}
