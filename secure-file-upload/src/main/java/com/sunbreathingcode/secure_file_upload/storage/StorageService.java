package com.sunbreathingcode.secure_file_upload.storage;

import java.io.InputStream;

public interface StorageService {

    // Saves the bytes and returns the generated storage key
    String store(InputStream content);

    // Opens the stored bytes for reading
    InputStream load(String key);

    void delete(String key);
}
