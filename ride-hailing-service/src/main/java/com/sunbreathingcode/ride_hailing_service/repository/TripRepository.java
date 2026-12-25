package com.sunbreathingcode.ride_hailing_service.repository;

import com.sunbreathingcode.ride_hailing_service.model.Trip;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface TripRepository extends JpaRepository<Trip, UUID> {
}
