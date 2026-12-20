package com.sunbreathingcode.soft_delete.controller.dto;

import java.time.Instant;
import java.util.UUID;

public record TrashedProjectResponse(UUID id, String name, Instant deletedAt, String deletedBy) {
}
