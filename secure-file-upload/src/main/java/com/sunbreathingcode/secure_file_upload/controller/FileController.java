package com.sunbreathingcode.secure_file_upload.controller;

import com.sunbreathingcode.secure_file_upload.controller.dto.DownloadedFile;
import com.sunbreathingcode.secure_file_upload.controller.dto.FileStatusResponse;
import com.sunbreathingcode.secure_file_upload.controller.dto.FileUploadResponse;
import com.sunbreathingcode.secure_file_upload.model.FileMetadata;
import com.sunbreathingcode.secure_file_upload.service.FileService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.UUID;

@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileController {

    private final FileService fileService;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<FileUploadResponse> upload(@RequestParam("file") MultipartFile file, Principal principal) {
        FileUploadResponse response = fileService.upload(file, principal.getName());
        HttpStatus status = response.duplicate() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(response);
    }

    @GetMapping("/{id}")
    public ResponseEntity<Resource> download(@PathVariable UUID id, Principal principal) {
        DownloadedFile file = fileService.download(id, principal.getName());
        FileMetadata meta = file.metadata();

        MediaType mediaType = meta.getContentType() != null ? MediaType.parseMediaType(meta.getContentType()) : MediaType.APPLICATION_OCTET_STREAM;

        return ResponseEntity
                .ok()
                .contentType(mediaType)
                .contentLength(meta.getSize())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition
                        .attachment()
                        .filename(meta.getOriginalFileName(), StandardCharsets.UTF_8)
                        .build()
                        .toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(new InputStreamResource(file.content()));
    }

    @GetMapping("/{id}/status")
    public FileStatusResponse status(@PathVariable UUID id, Principal principal) {
        return fileService.getStatus(id, principal.getName());
    }
}
