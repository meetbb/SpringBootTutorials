package com.sunbreathingcode.secure_file_upload.controller.dto;

public record FileUploadResponse(String storageKey, String originalFileName, long size) {

}
