package com.sunbreathingcode.secure_file_upload.service;

import java.io.IOException;
import java.io.InputStream;

public interface VirusScanner {
    boolean isClean(InputStream content) throws IOException;
}
