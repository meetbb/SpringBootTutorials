package com.sunbreathingcode.soft_delete.controller.dto;

import java.time.Instant;
import java.util.UUID;

public record TaskResponse(UUID id, UUID projectId, String title, boolean done, Instant createdAt) {
}
