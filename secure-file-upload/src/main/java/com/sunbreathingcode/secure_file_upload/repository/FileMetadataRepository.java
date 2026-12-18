package com.sunbreathingcode.secure_file_upload.repository;

import com.sunbreathingcode.secure_file_upload.model.FileMetadata;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface FileMetadataRepository extends JpaRepository<FileMetadata, UUID> {

    Optional<FileMetadata> findByIdAndOwner(UUID uuid, String owner);

    Optional<FileMetadata> findByOwnerAndChecksum(String owner, String checksum);
}
