package com.sunbreathingcode.secure_file_upload.service;

import com.sunbreathingcode.secure_file_upload.event.FileUploadEvent;
import com.sunbreathingcode.secure_file_upload.model.FileStatus;
import com.sunbreathingcode.secure_file_upload.repository.FileMetadataRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;
import java.time.Instant;

@RequiredArgsConstructor
public class PendingFileSweeper {

    private final FileMetadataRepository metadataRepository;
    private final ApplicationEventPublisher eventPublisher;

    @Scheduled(fixedDelay = 60_000)
    public void rescanStuckFiles() {
        Instant cutoff = Instant.now().minus(Duration.ofMinutes(2));
        metadataRepository
                .findByStatusAndCreatedAtBefore(FileStatus.PENDING, cutoff)
                .forEach(f -> eventPublisher.publishEvent(new FileUploadEvent(f.getId())));
    }
}
