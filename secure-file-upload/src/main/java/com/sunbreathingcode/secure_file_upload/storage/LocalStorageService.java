package com.sunbreathingcode.secure_file_upload.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

@Service
public class LocalStorageService implements StorageService {

    private final Path rootDir;
    /*
    * - Local disk is simple, but it doesn't scale across multiple app instances, because each instance
    * has its own disk. That's the reason for object storage in production.
    * - A flat folder of UUID files is fine for learning. At very large scale you would shard into subfolders,
    * for example ab/cd/abcd.... S3 doesn't need this.
    * */

    public LocalStorageService(@Value("${storage.local.root-dir}") String rootDir) {
        this.rootDir = Path.of(rootDir).toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.rootDir);
        } catch (IOException e) {
            throw new IllegalStateException("Could not create storage directory" + this.rootDir, e);
        }
    }

    private Path resolveSafely(String key) {
        Path target = rootDir.resolve(key).normalize();
        if (!target.startsWith(rootDir)) {
            throw new IllegalArgumentException("Invalid storage key");
        }
        return target;
    }

    @Override
    public String store(InputStream content) {
        String key = UUID.randomUUID().toString();
        try {
            Files.copy(content, resolveSafely(key));
            /*
            * Files.copy reads and writes in chunks, so memory use stays flat even for a 2 GB file.
            * It also fails if the file already exists, so a UUID collision can't silently overwrite
            * someone's file.
            * */
            return key;
        } catch (IOException e) {
            /* For now, we have wrapped this unchecked ones so the interface stays clean. */
            throw new UncheckedIOException("Failed to store file", e);
        }
    }

    @Override
    public InputStream load(String key) {
        try {
            return Files.newInputStream(resolveSafely(key));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read file: " + key, e);
        }
    }

    @Override
    public void delete(String key) {
        try {
            Files.deleteIfExists(resolveSafely(key));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete file: " + key, e);
        }
    }
}
