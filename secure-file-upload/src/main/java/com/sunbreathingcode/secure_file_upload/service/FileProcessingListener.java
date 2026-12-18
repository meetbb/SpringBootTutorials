package com.sunbreathingcode.secure_file_upload.service;

import com.sunbreathingcode.secure_file_upload.event.FileUploadEvent;
import com.sunbreathingcode.secure_file_upload.model.FileMetadata;
import com.sunbreathingcode.secure_file_upload.model.FileStatus;
import com.sunbreathingcode.secure_file_upload.repository.FileMetadataRepository;
import com.sunbreathingcode.secure_file_upload.storage.StorageService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;

@Component
@RequiredArgsConstructor
public class FileProcessingListener {

    private static final Logger log = LoggerFactory.getLogger(FileProcessingListener.class);

    private final FileMetadataRepository metadataRepository;
    private final StorageService storageService;
    private final VirusScanner virusScanner;

    @Async("fileProcessingExecutor")
    @EventListener
    public void onFileUploaded(FileUploadEvent event) {
        FileMetadata meta = metadataRepository.findById(event.fileId()).orElse(null);
        if (meta == null || meta.getStatus() != FileStatus.PENDING) {
            return;
        }
        try (InputStream in = storageService.load(meta.getStorageKey())) {
            if (virusScanner.isClean(in)) {
                meta.markAvailable();
            } else {
                meta.markRejected();
                log.warn("File {} rejected by scanner", meta.getId());
            }
        } catch (IOException | RuntimeException e) {
            log.error("Scan failed for file {}; leaving it PENDING", event.fileId(), e);
            return;
        }
        metadataRepository.save(meta);
        if (meta.getStatus() == FileStatus.REJECTED) {
            storageService.delete(meta.getStorageKey());
        }
    }
}
