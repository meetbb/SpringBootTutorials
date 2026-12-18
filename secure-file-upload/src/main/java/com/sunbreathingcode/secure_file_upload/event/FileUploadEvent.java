package com.sunbreathingcode.secure_file_upload.event;

import java.util.UUID;

public record FileUploadEvent(UUID fileId) {
}
