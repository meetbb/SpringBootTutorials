package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.dto.LocationUpdateRequest;
import com.sunbreathingcode.ride_hailing_service.service.DriverLocationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/drivers")
@RequiredArgsConstructor
public class DriverLocationController {

    private final DriverLocationService service;

    @PostMapping("/drivers/{id}/location")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateLocation(@PathVariable String driverId, @Valid @RequestBody LocationUpdateRequest request) {
        service.updateLocation(driverId, request.lat(), request.lng());
    }
}
