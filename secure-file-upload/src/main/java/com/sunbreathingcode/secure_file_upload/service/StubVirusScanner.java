package com.sunbreathingcode.secure_file_upload.service;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

@Component
public class StubVirusScanner implements VirusScanner {

    private static final String EICAR = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";

    @Override
    public boolean isClean(InputStream content) throws IOException {
        byte[] head = content.readNBytes(1024 * 1024); // stub: first 1MB only
        return !new String(head, StandardCharsets.ISO_8859_1).contains(EICAR);
    }
}
