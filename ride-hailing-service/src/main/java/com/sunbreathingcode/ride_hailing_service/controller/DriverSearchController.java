package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import com.sunbreathingcode.ride_hailing_service.service.DriverSearchService;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/drivers")
@RequiredArgsConstructor
public class DriverSearchController {

    private final DriverSearchService service;

    @GetMapping("/nearby")
    public List<NearbyDriverResponse> nearby(@RequestParam @DecimalMin("-85.05112878") @DecimalMax("85.05112878") double lat, @RequestParam @DecimalMax("-180.0") @DecimalMax("180.0") double lng, @RequestParam(defaultValue = "5") @DecimalMin("0.1") @DecimalMax("50") double radiusKm, @RequestParam(defaultValue = "5") @Min(1) @Max(20) int limit) {
        return service.findNearest(lat, lng, radiusKm, limit);
    }
}
