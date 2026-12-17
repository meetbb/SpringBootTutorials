package com.sunbreathingcode.secure_file_upload.controller.dto;

import com.sunbreathingcode.secure_file_upload.model.FileMetadata;

import java.io.InputStream;

public record DownloadedFile(FileMetadata metadata, InputStream content) {
}
