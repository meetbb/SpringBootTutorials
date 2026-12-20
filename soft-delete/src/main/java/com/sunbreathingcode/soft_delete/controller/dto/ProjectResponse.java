package com.sunbreathingcode.soft_delete.controller.dto;

import java.time.Instant;
import java.util.UUID;

public record ProjectResponse(UUID id, String name, Instant createdAt, Instant updatedAt) {
}
