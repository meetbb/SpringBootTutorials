package com.sunbreathingcode.ride_hailing_service.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

// nextBeforeAt and nextBeforeId together are the cursor for the next page. Both are null on the last page.
public record TripPage(List<TripSummary> trips, Instant nextBeforeAt, UUID nextBeforeId) {
}
