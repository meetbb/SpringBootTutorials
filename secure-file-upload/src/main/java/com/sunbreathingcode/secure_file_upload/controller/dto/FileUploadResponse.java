package com.sunbreathingcode.secure_file_upload.controller.dto;

import com.sunbreathingcode.secure_file_upload.model.FileStatus;

import java.util.UUID;

public record FileUploadResponse(UUID id, String originalFileName, long size, FileStatus status, boolean duplicate) {

}
