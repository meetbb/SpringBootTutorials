package com.sunbreathingcode.secure_file_upload.service;

import com.sunbreathingcode.secure_file_upload.exception.InvalidFileException;
import com.sunbreathingcode.secure_file_upload.exception.UnsupportedFileTypeException;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;

@Component
public class FileValidator {

    private static final FileType JPEG = new FileType("image/jpeg", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});

    private static final Map<String, FileType> ALLOWED = Map.of("png", new FileType("image/png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A}), "jpg", JPEG, "jpeg", JPEG, "pdf", new FileType("application/pdf", new byte[]{0x25, 0x50, 0x44, 0x46, 0x2D})   // "%PDF-"
    );

    public String validate(MultipartFile file) {
        if (file.isEmpty()) {
            throw new InvalidFileException("File must not be empty");
        }
        FileType type = ALLOWED.get(extensionOf(file.getOriginalFilename()));
        if (type == null) {
            throw new UnsupportedFileTypeException("Allowed types: " + ALLOWED.keySet());
        }
        if (!hasSignature(file, type.signature())) {
            throw new InvalidFileException("File content does not match its extension");
        }
        return type.contentType();
    }

    private String extensionOf(String filename) {
        if (filename == null || !filename.contains(".")) return "";
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private boolean hasSignature(MultipartFile file, byte[] signature) {
        try (InputStream in = file.getInputStream()) {
            byte[] header = in.readNBytes(signature.length);
            return Arrays.equals(header, signature);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read uploaded file", e);
        }
    }

    public String sanitizeFileName(String original) {
        String name = StringUtils.getFilename(StringUtils.cleanPath(original == null ? "" : original));
        if (name.isBlank()) return "unnamed";
        return name.length() > 255 ? name.substring(name.length() - 255) : name;
    }

    private record FileType(String contentType, byte[] signature) {
    }
}
