package com.sunbreathingcode.secure_file_upload.service;

import com.sunbreathingcode.secure_file_upload.controller.dto.FileUploadResponse;
import com.sunbreathingcode.secure_file_upload.storage.StorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

@Service
@RequiredArgsConstructor
public class FileService {

    private final StorageService storageService;

    public FileUploadResponse upload(MultipartFile file) {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("File must not be empty");
        }
        try (InputStream in = file.getInputStream()) {
            String key = storageService.store(in);
            return new FileUploadResponse(key, file.getOriginalFilename(), file.getSize());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read uploaded file", e);
        }
    }
}
