package com.sunbreathingcode.secure_file_upload.service;

import com.sunbreathingcode.secure_file_upload.controller.dto.DownloadedFile;
import com.sunbreathingcode.secure_file_upload.controller.dto.FileUploadResponse;
import com.sunbreathingcode.secure_file_upload.exception.ResourceNotFoundException;
import com.sunbreathingcode.secure_file_upload.model.FileMetadata;
import com.sunbreathingcode.secure_file_upload.repository.FileMetadataRepository;
import com.sunbreathingcode.secure_file_upload.storage.StorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FileService {

    private final StorageService storageService;
    private final FileMetadataRepository metadataRepository;
    private final FileValidator validator;

    public FileUploadResponse upload(MultipartFile file, String owner) {
        String contentType = validator.validate(file);
        String filename = validator.sanitizeFileName(file.getOriginalFilename());
        try (InputStream in = file.getInputStream()) {
            String key = storageService.store(in);
            try {
                FileMetadata meta = new FileMetadata(filename, key, contentType, file.getSize(), owner);
                FileMetadata saved = metadataRepository.save(meta);
                return new FileUploadResponse(saved.getId(), saved.getOriginalFileName(), saved.getSize(), saved.getStatus());
            } catch (RuntimeException e) {
                storageService.delete(key);
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read uploaded file", e);
        }
    }

    public DownloadedFile download(UUID id, String owner) {
        FileMetadata meta = metadataRepository
                .findByIdAndOwner(id, owner)
                .orElseThrow(() -> new ResourceNotFoundException("File not found: " + id));
        InputStream content = storageService.load(meta.getStorageKey());
        return new DownloadedFile(meta, content);
    }
}
