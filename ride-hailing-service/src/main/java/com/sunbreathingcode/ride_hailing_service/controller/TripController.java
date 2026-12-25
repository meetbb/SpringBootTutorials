package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.dto.CreateTripRequest;
import com.sunbreathingcode.ride_hailing_service.dto.TripResponse;
import com.sunbreathingcode.ride_hailing_service.model.TripStatus;
import com.sunbreathingcode.ride_hailing_service.service.TripService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/trips")
@RequiredArgsConstructor
public class TripController {

    private final TripService tripService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TripResponse create(@Valid @RequestBody CreateTripRequest request) {
        return TripResponse.from(tripService.requestTrip(request.riderId(), request.pickupLat(), request.pickupLng()));
    }

    @PostMapping("/{id}/arrive")
    public TripResponse arrive(@PathVariable UUID id) {
        return TripResponse.from(tripService.transition(id, TripStatus.DRIVER_ARRIVED));
    }

    @PostMapping("/{id}/start")
    public TripResponse start(@PathVariable UUID id) {
        return TripResponse.from(tripService.transition(id, TripStatus.IN_PROGRESS));
    }

    @PostMapping("/{id}/complete")
    public TripResponse complete(@PathVariable UUID id) {
        return TripResponse.from(tripService.transition(id, TripStatus.COMPLETED));
    }

    @PostMapping("/{id}/cancel")
    public TripResponse cancel(@PathVariable UUID id) {
        return TripResponse.from(tripService.transition(id, TripStatus.CANCELLED));
    }

    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable UUID id) {
        return tripService.openLocationStream(id);
    }
}
