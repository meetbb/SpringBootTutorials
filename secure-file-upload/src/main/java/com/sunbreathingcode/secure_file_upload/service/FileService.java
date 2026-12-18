package com.sunbreathingcode.secure_file_upload.service;

import com.sunbreathingcode.secure_file_upload.controller.dto.DownloadedFile;
import com.sunbreathingcode.secure_file_upload.controller.dto.FileStatusResponse;
import com.sunbreathingcode.secure_file_upload.controller.dto.FileUploadResponse;
import com.sunbreathingcode.secure_file_upload.event.FileUploadEvent;
import com.sunbreathingcode.secure_file_upload.exception.FileNotAvailableException;
import com.sunbreathingcode.secure_file_upload.exception.ResourceNotFoundException;
import com.sunbreathingcode.secure_file_upload.model.FileMetadata;
import com.sunbreathingcode.secure_file_upload.model.FileStatus;
import com.sunbreathingcode.secure_file_upload.repository.FileMetadataRepository;
import com.sunbreathingcode.secure_file_upload.storage.StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class FileService {

    private final StorageService storageService;
    private final FileMetadataRepository metadataRepository;
    private final FileValidator validator;
    private final ApplicationEventPublisher eventPublisher;

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java spec", e);
        }
    }

    private FileUploadResponse toResponse(FileMetadata meta, boolean duplicate) {
        return new FileUploadResponse(meta.getId(), meta.getOriginalFileName(), meta.getSize(), meta.getStatus(), duplicate);
    }

    public FileUploadResponse upload(MultipartFile file, String owner) {
        String contentType = validator.validate(file);
        String filename = validator.sanitizeFileName(file.getOriginalFilename());
        MessageDigest digest = newSha256();
        String key;
        try (InputStream in = new DigestInputStream(file.getInputStream(), digest)) {
            key = storageService.store(in);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read uploaded file", e);
        }
        String checksum = HexFormat.of().formatHex(digest.digest());
        try {
            Optional<FileMetadata> existing = metadataRepository.findByOwnerAndChecksum(owner, checksum);
            if (existing.isPresent()) {
                storageService.delete(key);
                return toResponse(existing.get(), true);
            }

            FileMetadata saved = metadataRepository.save(new FileMetadata(filename, key, contentType, file.getSize(), owner, checksum));
            publishScanRequest(saved.getId());
            return toResponse(saved, false);
        } catch (DataIntegrityViolationException e) {
            storageService.delete(key);
            FileMetadata winner = metadataRepository.findByOwnerAndChecksum(owner, checksum).orElseThrow(() -> e);
            return toResponse(winner, true);
        } catch (RuntimeException e) {
            storageService.delete(key);
            throw e;
        }
    }

    public DownloadedFile download(UUID id, String owner) {
        FileMetadata meta = metadataRepository
                .findByIdAndOwner(id, owner)
                .orElseThrow(() -> new ResourceNotFoundException("File not found: " + id));
        if (meta.getStatus() != FileStatus.AVAILABLE) {
            throw new FileNotAvailableException("File is not available (status: " + meta.getStatus() + ")");
        }
        InputStream content = storageService.load(meta.getStorageKey());
        return new DownloadedFile(meta, content);
    }

    private void publishScanRequest(UUID fileId) {
        try {
            eventPublisher.publishEvent(new FileUploadEvent(fileId));
        } catch (RuntimeException e) {
            log.warn("Could not enqueue scan for {}; sweeper will retry", fileId, e);
        }
    }

    public FileStatusResponse getStatus(UUID id, String owner) {
        FileMetadata meta = metadataRepository
                .findByIdAndOwner(id, owner)
                .orElseThrow(() -> new ResourceNotFoundException("File not found: " + id));
        return new FileStatusResponse(meta.getId(), meta.getStatus());
    }
}
