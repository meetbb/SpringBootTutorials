# What we're building

A Spring Boot service with the following:
- An endpoint to upload a file to local "blob" storage, which is a folder on disk standing in for S3.
- An endpoint to download that file.
- A metadata record for each file in a database.
- Security, meaning authentication plus validation of what gets uploaded.
- Large-file handling, through streaming instead of loading whole files into
    memory.
- Async processing after upload, which is the queue and virus-scan box in your
    diagram.
- A Docker container at the end, so AWS integration is easy later.

Proposed checkpoints

| #  | Checkpoint  | Key idea  |
|:----------|:----------|:----------|
| 1    | Project setup    | Spring Boot skeleton, folder layout    |
| 2    | Storage abstraction (StorageService with a local-disk implementation)    | An interface lets us swap in S3 later without touching controllers    |
| 3    | Basic upload endpoint (POST /files)    | Multipart handling, streaming to disk    |
| 4    | Metadata in the DB (id, original name, size, type, checksum, status)    | Never use the user's filename as the on-disk path, because of path traversal    |
| 5    | Download endpoint (GET /files/{id}    | Streaming the response, Content-Disposition, 404 handling    |
| 6    | Upload validation    | Size limits, allowed types, checking file content instead of trusting the extension    |
| 7    | Security    | Authentication and per-user file ownership     |
| 8    | Large files and checksum/dedup    | Streaming, SHA-256, a note on chunked or multipart upload    |
| 9    | Async processing    | Status PENDING -> SCANNED, an event or queue, a stub virus scan    |
| 10    | Containerize    | Dockerfile and docker-compose, with a volume for storage    |

  
The design choices will be explained as we reach each checkpoint. Examples are streaming versus buffering, and server-proxied upload versus presigned URLs. Your diagram shows presigned URLs as the production path, and the red /file/upload arrow is the simpler path we build 

We're building a secure Spring Boot file upload/download API with local storage, and I've laid out a ten-checkpoint plan without touching any files. Next, please answer my six setup questions (build tool, Java version, database, auth, async queue, constructors) so I can give Checkpoint 1. (turn off recaps in /config)


## Checkpoint 1: Project setup and a "hello" endpoint

Recap: There's nothing to recap yet. We've only agreed on the stack: Maven, Java 21, Postgres, HTTP Basic, @Async now and Kafka later.

What we'll do

1. Generate the Spring Boot skeleton.
2. Choose a package layout.
3. Add a ping endpoint to prove the app runs.

### Step 1: Generate the project

Go to start.spring.io and set:

Dependencies for now: only Spring Web and Lombok.

  Trade-off: Initializr would let you add JPA, Postgres, Security and Validation
  right now. I'd leave them out. If you add Postgres without a datasource
  configured, the app won't start, and you'd have a broken app at checkpoint 1.
  Adding each dependency when its checkpoint arrives also helps you see what
  each one does. In an interview, that is how you explain your thinking as you
  go.

  Unzip it somewhere. For example, you could put it inside
  java_system_design_problems/ next to the markdown files. Tell me if you'd
  rather it live elsewhere.

### Step 2: Package layout

  Create these empty packages under com.meet.secureupload:

  controller   // HTTP layer: receives requests, returns responses
  service      // business logic
  storage      // where bytes live (local disk now, S3 later)
  model        // JPA entities (checkpoint 4)
  repository   // DB access (checkpoint 4)
  config       // security and async config

  Why layers? The controller shouldn't know whether files live on disk or in S3.
  The storage package is separate on purpose. In checkpoint 2 it gets an
  interface, so moving to AWS later means adding one class and changing no
  controllers.

  ### Step 3: A ping endpoint

  In controller, create HealthController:
```java
  @RestController
  @RequestMapping("/api")
  public class HealthController {

      @GetMapping("/ping")
      public String ping() {
          return "pong";
      }
  }
```
  - @RestController marks the class as an HTTP handler whose return values go
    straight into the response body.
  - @RequestMapping("/api") prefixes every route in the class.
  - @GetMapping("/ping") maps GET /api/ping to the method.

  ### Step 4: Run and verify

  From the project folder, run ./mvnw spring-boot:run. Then open Postman and
  send GET http://localhost:8080/api/ping. You should get pong.

  
  ## Checkpoint 2: Storage abstraction

  Recap: In Checkpoint 1 we generated the project, created the package layout
  (controller, service, storage, model, repository, config), and added a
  /api/ping endpoint.

  What we'll do

  Build a StorageService interface and a LocalStorageService that saves bytes to
  a folder on disk. There's no HTTP and no database yet. This layer only knows
  how to store, read and delete bytes.

  Design decisions

  1. Interface plus implementation. Your diagram shows object storage (S3 or
  Azure Blob), and this task says to integrate AWS later. If the controller only
  talks to StorageService, adding S3 means writing one new class,
  S3StorageService, with no controller changes. In an interview this is the main
  point to make. It's also why we use a "storage key", not a path.

  2. The interface takes an InputStream, not Spring's MultipartFile.
  MultipartFile is a web-layer type. If the storage layer depended on it, you
  couldn't reuse it from a Kafka consumer or a test. An InputStream also lets us
  stream bytes to disk instead of loading a whole file into memory. That
  matters for the large-file requirement.

  3. The storage key is generated by us, never the user's filename. A client
  could upload a file named ../../etc/passwd. If we used that as a path, it
  would be a path traversal attack. We'll generate a random key (a UUID) and
  keep the original filename only as metadata in the DB in Checkpoint 4. As a
  second layer of defence, the local implementation will check that the resolved
  path stays inside the storage root.

  ### Step 1: The interface

  Create storage/StorageService.java:
```java
  public interface StorageService {

      // Saves the bytes and returns the generated storage key
      String store(InputStream content);

      // Opens the stored bytes for reading
      InputStream load(String key);

      void delete(String key);
  }
```
  For now store generates the key itself, so callers can't choose where files
  go. Later we may add exists(key) if we need it.

  ### Step 2: Configuration

  In `src/main/resources/application.properties`:

  `storage.local.root-dir=./storage-data`

  Keeping the path in config means Docker can mount a volume at a different
  location later without a code change.

  Also add storage-data/ to your .gitignore. You don't want uploaded files
  committed.

  ### Step 3: The local implementation

  Create storage/LocalStorageService.java, starting with the skeleton:
```java
  @Service
  public class LocalStorageService implements StorageService {

      private final Path rootDir;

      public LocalStorageService(@Value("${storage.local.root-dir}") String
  rootDir) {
          this.rootDir = Path.of(rootDir).toAbsolutePath().normalize();
          try {
              Files.createDirectories(this.rootDir);
          } catch (IOException e) {
              throw new IllegalStateException("Could not create storage 
  directory " + this.rootDir, e);
          }
      }
  }
```
  This is a hand-written constructor, as you prefer.
  toAbsolutePath().normalize() collapses .. segments so that our safety check in
  the next step works correctly. Failing at startup if the folder can't be
  created is better than failing on the first upload.

  Next, a private helper that turns a key into a safe path:

```java
  private Path resolveSafely(String key) {
      Path target = rootDir.resolve(key).normalize();
      if (!target.startsWith(rootDir)) {
          throw new IllegalArgumentException("Invalid storage key");
      }
      return target;
  }
```

  Even though we generate the keys, this guards against bugs elsewhere in the
  code. Nothing outside the root folder can be reached, whatever string reaches
  this method.

  Now the three interface methods:

```java
  @Override
  public String store(InputStream content) {
      String key = UUID.randomUUID().toString();
      try {
          Files.copy(content, resolveSafely(key));
          return key;
      } catch (IOException e) {
          throw new UncheckedIOException("Failed to store file", e);
      }
  }

  @Override
  public InputStream load(String key) {
      try {
          return Files.newInputStream(resolveSafely(key));
      } catch (IOException e) {
          throw new UncheckedIOException("Failed to read file " + key, e);
      }
  }

  @Override
  public void delete(String key) {
      try {
          Files.deleteIfExists(resolveSafely(key));
      } catch (IOException e) {
          throw new UncheckedIOException("Failed to delete file " + key, e);
      }
  }
```
  - Files.copy(InputStream, Path) reads and writes in chunks, so memory use
    stays flat even for a 2 GB file. It also fails if the file already exists,
    so a UUID collision can't silently overwrite someone's file.
  - Checked IOExceptions are wrapped in unchecked ones so the interface stays
    clean. In Checkpoint 5 we'll turn a missing file into a proper 404.

  Trade-offs to mention in an interview

  - Local disk is simple, but it doesn't scale across multiple app instances,
    because each instance has its own disk. That's the reason for object storage
    in production.
  - A flat folder of UUID files is fine for learning. At very large scale you'd
    shard into subfolders, for example ab/cd/abcd.... S3 doesn't need this.

## Checkpoint 3: Upload endpoint

  Recap:
  - Checkpoint 1: project skeleton, package layout, /api/ping.
  - Checkpoint 2: StorageService interface and LocalStorageService. It streams
    bytes to disk under a random UUID key, with a path-traversal guard.

  What we'll do

  Add POST /api/files, which accepts a file from Postman and saves it through
  StorageService. We'll add a thin service layer between the controller and
  storage. There's no database yet, so the response will return the storage key
  and basic info. The DB comes in Checkpoint 4.

  Design decisions

  1. Multipart form upload (multipart/form-data). It's the standard way browsers
  and Postman send files. The alternative is a raw binary body
  (application/octet-stream). That is simpler for large files, but it can't
  carry extra fields like a description. Multipart is the expected answer for a
  basic interview design.

  2. Controller → Service → Storage. The controller only handles HTTP. The
  service holds the logic (validation, metadata later). Storage only handles
  bytes. In Checkpoint 4 the service will also write to the DB, so having it now
  saves refactoring.

  3. What about memory? When Tomcat receives a multipart request, it doesn't
  hold a big file in RAM. Above a small threshold it spools the data to a temp
  file, and file.getInputStream() reads from that. The downside is that each
  upload is written to disk twice, once to the temp file and once to our
  storage. For large files in production, the alternative is presigned URLs,
  where the client uploads straight to S3 and our API never touches the bytes.
  That's the /files/presigned-upload arrow in your diagram. It's a good point to
  raise in an interview, but our server-proxied version is the right place to
  start.

  ### Step 1: Multipart limits

  Add to application.properties:

```properties
  spring.servlet.multipart.max-file-size=100MB
  spring.servlet.multipart.max-request-size=100MB
```

  The defaults are 1 MB, so uploads would fail with a 413-type error until this
  is set. These limits protect the server from someone sending a huge request.
  We'll handle the error response properly in Checkpoint 6.

  ### Step 2: A response object

  Create controller/dto/FileUploadResponse.java, or put it in model if you
  prefer:

```java
  public record FileUploadResponse(String storageKey, String originalFilename,
  long size) {}
```

  A record is a short way to write an immutable class. We use a DTO so the API
  response is separate from our internals. In Checkpoint 4 it will change to
  return the DB file id.

  ### Step 3: The service

  Create service/FileService.java:

```java
  @Service
  public class FileService {

      private final StorageService storageService;

      public FileService(StorageService storageService) {
          this.storageService = storageService;
      }

      public FileUploadResponse upload(MultipartFile file) {
          if (file.isEmpty()) {
              throw new IllegalArgumentException("File must not be empty");
          }
          try (InputStream in = file.getInputStream()) {
              String key = storageService.store(in);
              return new FileUploadResponse(key, file.getOriginalFilename(),
  file.getSize());
          } catch (IOException e) {
              throw new UncheckedIOException("Could not read uploaded file", e);
          }
      }
  }
```

  - The try-with-resources closes the stream even if something fails, so there
    are no leaked file handles.
  - getOriginalFilename() is user-controlled text. We only echo it back as data.
    It never becomes a path.
  - For now the empty-file check throws IllegalArgumentException. In Checkpoint
    6 we'll map this to a clean 400 response.

  ### Step 4: The controller

  Create controller/FileController.java:

```java
  @RestController
  @RequestMapping("/api/files")
  public class FileController {

      private final FileService fileService;

      public FileController(FileService fileService) {
          this.fileService = fileService;
      }

      @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
      public ResponseEntity<FileUploadResponse> upload(@RequestParam("file")
  MultipartFile file) {
          FileUploadResponse response = fileService.upload(file);
          return ResponseEntity.status(HttpStatus.CREATED).body(response);
      }
  }
```
  - @RequestParam("file") means the form field must be named file.
  - We return 201 Created, not 200, because the request creates a resource.
    That's the correct REST status.

  ### Step 5: Test in Postman

  1. Method POST, URL http://localhost:8080/api/files.
  2. Body → form-data. Add a key named file and change its type from Text to
     File using the dropdown on the right of the key field. Then choose a file.
  3. Send. You should get 201 with JSON like:
  { "storageKey": "3f2c...-uuid", "originalFilename": "photo.png", "size": 48213
  }
  4. Check that storage-data/ now has a file named by that UUID. Open it to
     confirm it matches your original, for example by comparing sizes.

  Also try an upload with an empty file. It will give a 500 for now, which
  Checkpoint 6 fixes.


## Checkpoint 4: Metadata in Postgres

  Recap:
  - Checkpoint 2: StorageService stores bytes under a random UUID key.
  - Checkpoint 3: POST /api/files accepts multipart uploads through
    FileController → FileService → StorageService. It returns the storage key.

  What we'll do

  Record each upload in a database table: who/what/when/how big. The bytes stay
  on disk, and the metadata goes in Postgres. Then the upload response returns a
  file id instead of the storage key.

  Design decisions

  1. Bytes in storage, metadata in a DB. Blob stores can't query ("list my
  files", "files still pending scan"). Databases are bad at holding big binary
  data. Each does what it's good at. This split is the core of your architecture
  diagram.

  2. A public id that is separate from storageKey. The client only ever sees the
  id. The storageKey is internal. If we later move files from local disk to S3
  or reorganise folders, the API doesn't change. It also stops clients from
  guessing storage paths.

  3. A status field. Files start as PENDING. In Checkpoint 9 the async scan
  moves them to AVAILABLE or REJECTED. Adding the column now means no migration
  later.

  4. Schema management. We'll use ddl-auto=update, where Hibernate creates the
  table from the entity. It's fast, which suits a 90-minute interview. In
  production you'd use a migration tool like Flyway so schema changes are
  versioned and reviewed.

  ### Step 1: Postgres

  You haven't said whether you have Postgres available, so here's a standalone
  docker-compose.yml for the project root (next to pom.xml):

```yaml
services:
  postgres:
    image: postgres:16
    environment:
      POSTGRES_DB: fileupload
      POSTGRES_USER: fileupload
      POSTGRES_PASSWORD: fileupload
    ports:
      - "5433:5432"
    volumes:
      - pgdata:/var/lib/postgresql/data

volumes:
  pgdata:
```

I used host port 5433 so it won't clash if you already have Postgres on 5432 from your other projects. Start it with docker compose up -d. If you'd rather use an existing Postgres, tell me and I'll adjust the connection settings.

### Step 2: Dependencies

  Add to pom.xml inside <dependencies>:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-jpa</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

  Reload Maven afterwards. Spring Boot manages both versions, so you don't
  specify them.

  Step 3: Configuration

  Add to application.properties:

```xml
spring.datasource.url=jdbc:postgresql://localhost:5433/fileupload
spring.datasource.username=fileupload
spring.datasource.password=fileupload
spring.jpa.hibernate.ddl-auto=update
spring.jpa.open-in-view=false
```

open-in-view=false stops Spring from holding a DB connection open for the whole HTTP request. It matters for slow uploads and downloads, which would otherwise tie up a connection for the whole transfer. Credentials are hard-coded for learning. In production they'd come from environment variables or a secrets manager.

### Step 4: Status enum

Create model/FileStatus.java:

```java
public enum FileStatus {
   PENDING, AVAILABLE, REJECTED
}
```

### Step 5: The entity

Create model/FileMetadata.java:

```java
@Entity
@Table(name = "file_metadata")
public class FileMetadata {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private String originalFilename;

    @Column(nullable = false, unique = true)
    private String storageKey;

    private String contentType;

    @Column(nullable = false)
    private long size;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private FileStatus status;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    protected FileMetadata() { }   // required by JPA

    // plus getters and setters (or Lombok, your choice)
}
```

Notes:
- EnumType.STRING stores "PENDING", not 0. If someone reorders the enum later, the stored ordinals would silently change meaning, so always use STRING.
- JPA needs a no-argument constructor. Lombok's @NoArgsConstructor(access = PROTECTED), @Getter and @Setter would fit here. You decide.
- Set createdAt = Instant.now() and status = PENDING when you create the object in the service. Use Instant (UTC) because it avoids time-zone bugs.

### Step 6: The repository

Create repository/FileMetadataRepository.java:

```java
public interface FileMetadataRepository extends JpaRepository<FileMetadata, UUID> { }
```

  That's the whole file. Spring Data generates the implementation (save,
  findById, etc.).

### Step 7: Update the DTO and service

  Change the response record to:

```java
public record FileUploadResponse(UUID id, String originalFilename, long size, FileStatus status) {}
```

  In FileService, inject FileMetadataRepository through the constructor, then
  change the upload logic to:

```java
try (InputStream in = file.getInputStream()) {
    String key = storageService.store(in);
    try {
        FileMetadata meta = new FileMetadata();
        meta.setOriginalFilename(file.getOriginalFilename());
        meta.setStorageKey(key);
        meta.setContentType(file.getContentType());
        meta.setSize(file.getSize());
        meta.setStatus(FileStatus.PENDING);
        meta.setCreatedAt(Instant.now());
        FileMetadata saved = metadataRepository.save(meta);
        return new FileUploadResponse(saved.getId(), saved.getOriginalFilename(), saved.getSize(), saved.getStatus());
    } catch (RuntimeException e) {
        storageService.delete(key);   // don't leave an orphan file behind
        throw e;
    }
} catch (IOException e) {
    throw new UncheckedIOException("Could not read uploaded file", e);
}
```

## Checkpoint 5: Download endpoint

  Recap:
  - Checkpoint 2: StorageService stores and loads bytes by storage key.
  - Checkpoint 3: POST /api/files accepts multipart uploads.
  - Checkpoint 4: each upload also gets a file_metadata row in Postgres, with a
    public id (separate from the storage key) and status PENDING.

  What we'll do

  Add GET /api/files/{id}. It looks up the metadata row, opens the bytes from
  storage, and streams them back to the client with the right headers.

  Design decisions

  1. Look up by id, not by storage key. The client never learns where or how the
  bytes are stored. The metadata row is the source of truth. It tells us the
  original filename and size, and which storage key to open.

  2. Stream; don't load into memory. StorageService.load returns an InputStream,
  and we hand it to Spring, which copies it to the response in small chunks. A
  2 GB download uses the same small amount of memory as a 2 KB one. If we used
  byte[], concurrent downloads would exhaust the heap.

  3. Safe headers. Two details matter for a "secure" API:
  - Content-Disposition: attachment makes the browser download the file instead
    of rendering it. Otherwise an uploaded .html file could run script in your
    site's origin (stored XSS). We'll build the header with Spring's
    ContentDisposition builder, which escapes and encodes the filename properly.
    Never build it by string concatenation, because a filename containing
    quotes or newlines could inject headers.
  - X-Content-Type-Options: nosniff stops browsers from guessing a different
    type than the one we declare.
  4. 404 for unknown ids. We'll throw a not-found exception that Spring turns
  into a proper 404.

### Step 1: A not-found exception

Create exception/FileNotFoundException. I'd name it ResourceNotFoundException so it doesn't clash with java.io.FileNotFoundException:

```java
@ResponseStatus(HttpStatus.NOT_FOUND)
public class ResourceNotFoundException extends RuntimeException {
    public ResourceNotFoundException(String message) {
        super(message);
    }
}
```

`@ResponseStatus` is the simplest approach: when this exception escapes a controller, Spring replies 404. In Checkpoint 6 we'll replace it with a central @RestControllerAdvice that gives all errors a consistent JSON body.

### Step 2: A small holder for the result

The controller needs both the metadata (for headers) and the stream (for the body). In the service package:

```java
public record DownloadedFile(FileMetadata metadata, InputStream content) {}
```

### Step 3: Service method

In FileService:

```java
public DownloadedFile download(UUID id) {
    FileMetadata meta = metadataRepository.findById(id)
            .orElseThrow(() -> new ResourceNotFoundException("File not found: 
" + id));
    InputStream content = storageService.load(meta.getStorageKey());
    return new DownloadedFile(meta, content);
}
```

  Edge case: if the DB row exists but the file is missing on disk, load throws
  and the client gets a 500. That's reasonable, because it means our data is
  inconsistent and someone should look at it. It isn't the client's mistake, so
  it shouldn't be a 404.

### Step 4: Controller endpoint

  In FileController:

```java
  @GetMapping("/{id}")
  public ResponseEntity<Resource> download(@PathVariable UUID id) {
      DownloadedFile file = fileService.download(id);
      FileMetadata meta = file.metadata();

      MediaType mediaType = meta.getContentType() != null
              ? MediaType.parseMediaType(meta.getContentType())
              : MediaType.APPLICATION_OCTET_STREAM;

      return ResponseEntity.ok()
              .contentType(mediaType)
              .contentLength(meta.getSize())
              .header(HttpHeaders.CONTENT_DISPOSITION,
                      ContentDisposition.attachment()
                              .filename(meta.getOriginalFilename(),
  StandardCharsets.UTF_8)
                              .build().toString())
              .header("X-Content-Type-Options", "nosniff")
              .body(new InputStreamResource(file.content()));
  }
```

  - @PathVariable UUID id: if someone sends /api/files/abc, Spring rejects it
    with a 400 before our code runs.
  - InputStreamResource wraps the stream, and Spring closes it after the
    response is written.
  - Resource is org.springframework.core.io.Resource.
  - MediaType.parseMediaType throws on a malformed type string. Since the stored
    value is client-supplied, a bad value could cause a 500. That's another
    reason Checkpoint 6 will validate types on upload.

### Step 5: Test in Postman

  1. Upload a file with POST /api/files and copy the returned id.
  2. Send GET http://localhost:8080/api/files/<id>. In Postman, use the Send and
     Download button to save the file, or open the Body → Preview tab for
     images and text.
  3. Compare the downloaded file with the original. The sizes and content should
     be identical.
  4. Check the response Headers tab for Content-Disposition, Content-Type,
     Content-Length and X-Content-Type-Options.
  5. Try a random UUID, such as 00000000-0000-0000-0000-000000000000, and expect
     404. Try /api/files/hello and expect 400.

  
How to get the right id
- Upload again and copy id from the response, or
- Look it up for an existing file:

```bash
docker compose exec postgres psql -U fileupload -d fileupload -c 'SELECT id, storage_key, original_filename FROM file_metadata;'
```

  Use the id column in GET http://localhost:8080/api/files/<id>.

## Checkpoint 6: Upload validation and error handling

  Recap:
  - Checkpoint 3: POST /api/files accepts multipart uploads.
  - Checkpoint 4: metadata goes into Postgres, and files start as PENDING.
  - Checkpoint 5: GET /api/files/{id} streams the file back with safe headers.
    We noted that the stored contentType was client-supplied and untrusted.

  What we'll do

  1. Validate uploads. Reject empty files, disallowed types, and files whose
     content doesn't match what they claim to be.
  2. Clean up the filename before we store it as metadata.
  3. Return errors in one consistent JSON format, replacing the raw 500s and
     ad-hoc @ResponseStatus.

  Design decisions

  1. Allowlist, not denylist. "Block .exe" is a losing game, because there are
  always more dangerous formats (.html, .svg, .jar, ...). We list the few types
  we accept and reject everything else.

  2. Check the content, not just the extension or the Content-Type header. Both
  are client-controlled. Anyone can rename malware.exe to photo.png. Real file
  formats start with fixed "magic bytes" (a PNG always begins 89 50 4E 47...),
  so we check the first few bytes against the claimed extension. It isn't
  perfect, since a crafted file can be a valid PNG and something else. That's
  why virus scanning exists in Checkpoint 9. Validation is the cheap first
  layer.

  3. Hand-written magic-byte checks, not Apache Tika. Tika detects hundreds of
  formats, and you'd use it in production. For an interview-sized project, three
  signatures are easy to explain, add no dependency, and show you understand
  the idea.

  4. Store a content type that we decide. After validation we know the type, so
  we save the canonical image/png from our allowlist and ignore the client's
  header. That closes the Checkpoint 5 gap, because parseMediaType will never
  see attacker-controlled strings.

  5. ProblemDetail (RFC 9457) for errors. Spring has it built in. Every error
  looks like { "status": 400, "title": "Bad Request", "detail": "..." }, which
  is a standard format clients can rely on. We also never leak stack traces in a
  500.

### Step 1: Two exceptions

  In exception/:

```java
  public class InvalidFileException extends RuntimeException {
      public InvalidFileException(String message) { super(message); }
  }

  public class UnsupportedFileTypeException extends RuntimeException {
      public UnsupportedFileTypeException(String message) { super(message); }
  }
```

  Since the global handler (step 3) will map these, you can remove
  @ResponseStatus from ResourceNotFoundException.

### Step 2: The validator

  Create service/FileValidator.java. First the allowlist:

```java
  @Component
  public class FileValidator {

      private record FileType(String contentType, byte[] signature) {}

      private static final FileType JPEG =
              new FileType("image/jpeg", new byte[]{(byte) 0xFF, (byte) 0xD8,
  (byte) 0xFF});

      private static final Map<String, FileType> ALLOWED = Map.of(
              "png", new FileType("image/png",
                      new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A,
  0x1A, 0x0A}),
              "jpg", JPEG,
              "jpeg", JPEG,
              "pdf", new FileType("application/pdf",
                      new byte[]{0x25, 0x50, 0x44, 0x46, 0x2D})   // "%PDF-"
      );
```

The main method returns the trusted content type:
```java
    public String validate(MultipartFile file) {
        if (file.isEmpty()) {
            throw new InvalidFileException("File must not be empty");
        }
        FileType type = ALLOWED.get(extensionOf(file.getOriginalFilename()));
        if (type == null) {
            throw new UnsupportedFileTypeException("Allowed types: " +
ALLOWED.keySet());
        }
        if (!hasSignature(file, type.signature())) {
            throw new InvalidFileException("File content does not match its 
extension");
        }
        return type.contentType();
    }
```

  The helpers:

```java
      private String extensionOf(String filename) {
          if (filename == null || !filename.contains(".")) return "";
          return filename.substring(filename.lastIndexOf('.') +
  1).toLowerCase(Locale.ROOT);
      }

      private boolean hasSignature(MultipartFile file, byte[] signature) {
          try (InputStream in = file.getInputStream()) {
              byte[] header = in.readNBytes(signature.length);
              return Arrays.equals(header, signature);
          } catch (IOException e) {
              throw new UncheckedIOException("Could not read uploaded file", e);
          }
      }
```

  Reading the header from one getInputStream() doesn't consume the data for the
  later store call, because each getInputStream() call gives a fresh stream. We
  read only the first few bytes, so it costs almost nothing.

  Add a filename cleaner too:

```java
public String sanitizeFilename(String original) {
    String name = StringUtils.getFilename(StringUtils.cleanPath(original == null ? "" : original));
    if (name == null || name.isBlank()) return "unnamed";
    return name.length() > 255 ? name.substring(name.length() - 255) : name;
}
```

  StringUtils here is Spring's (org.springframework.util). cleanPath turns
  ..\..\evil.png into a normal path, and getFilename keeps only the part after
  the last /. We never use the name as a path, but a clean value is safer in
  headers, logs and any future UI. The 255 cap matches the DB column's default
  length. Note that extensionOf runs on the raw name, which is fine, since only
  the last extension matters.

### Step 3: Global error handler

  Create exception/GlobalExceptionHandler.java:

```java
  @RestControllerAdvice
  public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

      private static final Logger log =
  LoggerFactory.getLogger(GlobalExceptionHandler.class);

      @ExceptionHandler(ResourceNotFoundException.class)
      public ProblemDetail handleNotFound(ResourceNotFoundException ex) {
          return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND,
  ex.getMessage());
      }

      @ExceptionHandler(InvalidFileException.class)
      public ProblemDetail handleInvalid(InvalidFileException ex) {
          return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
  ex.getMessage());
      }

      @ExceptionHandler(UnsupportedFileTypeException.class)
      public ProblemDetail handleUnsupported(UnsupportedFileTypeException ex) {
          return
  ProblemDetail.forStatusAndDetail(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
  ex.getMessage());
      }

      @ExceptionHandler(Exception.class)
      public ProblemDetail handleUnexpected(Exception ex) {
          log.error("Unexpected error", ex);
          return
  ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected
  error");
      }
  }
```

  Extending ResponseEntityExceptionHandler gives us standard handling, also in
  ProblemDetail form, for things Spring already knows. It covers a missing file
  part (400), a bad UUID in the path (400), an oversized upload (413) and a
  wrong HTTP method (405). Our methods add the application-specific ones. The
  catch-all Exception handler logs the real error for us but tells the client
  nothing about internals. Spring picks the most specific handler, so it doesn't
  override the others.

### Step 4: Use the validator in FileService

  Inject FileValidator through the constructor, remove the old isEmpty check,
  and change the start of upload:

```java
String contentType = fileValidator.validate(file);
String filename = fileValidator.sanitizeFilename(file.getOriginalFilename());
```

  Then build the entity with filename and contentType instead of
  file.getOriginalFilename() and file.getContentType(). Validation runs before
  we touch storage, so a rejected file leaves no trace on disk.

### Step 5: Test cases in Postman

| Test  | Expected  |
|:----------|:----------|
| Valid .png / .jpg / .pdf    |     |
| Empty file with a valid name    | 404 "File must not be empty"    |
| .txt file    | 415    |
| Rename a .txt to fake.png and upload    | 400 "content does not match"    |
| POST multipart with no file part    | 400    |
| GET /api/files/<random UUID>    | 404 with JSON body    |
| GET /api/files/hello    | 400 with JSON body    |
| File larger than the limit    | 413    |

For the 413 test, temporarily set spring.servlet.multipart.max-file-size=1MB and upload a bigger PDF. Then set it back to 100MB. Also check in Postgres that content_type is now image/png etc., even if you send a bogus Content-Type for the part.

## Checkpoint 7: Security (HTTP Basic and file ownership)

  Recap:
  - Checkpoints 2–5: upload and download work through FileController → 
    FileService → StorageService, with metadata in Postgres.
  - Checkpoint 6: uploads are validated (allowlist plus magic bytes), and every
    error returns the same JSON via GlobalExceptionHandler.

  The problem now

  Anyone who can reach the server can upload files, and anyone who guesses or
  gets an id can download any file. This checkpoint adds two things:
  1. Authentication: who are you?
  2. Authorization (ownership): is this file yours?

  Most real data leaks come from missing ownership checks, not from broken
  login. This is known as IDOR (insecure direct object reference). Doing only
  step 1 would make the API look secure while leaving this hole open.

  Design decisions

  1. HTTP Basic. It's what we agreed on. The client sends Authorization: Basic 
  base64(user:password) on every request. It's trivial to use from Postman and
  has no login or token state. The weakness is that base64 isn't encryption, so
  it must only run over HTTPS. In production you'd put TLS in front, and for a
  real product you'd switch to JWT/OAuth2.

  2. In-memory users with BCrypt hashes. For an interview, two hard-coded users
  (alice, bob) are enough to demonstrate ownership. Passwords are still stored
  hashed with BCrypt, because storing plain text is a habit you don't want even
  in demos. The next step up would be a users table in Postgres. These
  credentials are for learning only and would never be committed in a real
  project.

  3. Stateless, with CSRF disabled. CSRF attacks rely on browsers automatically
  sending a session cookie. We have no cookies or sessions, because credentials
  come with every request. So CSRF protection adds nothing here and we turn it
  off. If you ever add cookie-based login, you must turn it back on.

  4. Ownership returns 404, not 403. If bob requests alice's file and we say
  "403 Forbidden", we've told him the file exists. Answering "404 Not Found"
  gives away nothing. We do this with a single query, findByIdAndOwner.

### Step 1: Dependency

  Add to pom.xml and reload Maven:

```xml
  <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-security</artifactId>
  </dependency>
```

  Warning: as soon as this is on the classpath, every endpoint, including 
  /api/ping, requires a login and Spring prints a random password in the
  console. Next we configure it properly.

### Step 2: Security configuration

  Create config/SecurityConfig.java. First the rules:

```java
  @Configuration
  @EnableWebSecurity
  public class SecurityConfig {

      @Bean
      public SecurityFilterChain filterChain(HttpSecurity http) throws Exception
  {
          http
              .csrf(csrf -> csrf.disable())
              .sessionManagement(s ->
  s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
              .authorizeHttpRequests(auth -> auth
                  .requestMatchers("/api/ping").permitAll()
                  .anyRequest().authenticated())
              .httpBasic(Customizer.withDefaults());
          return http.build();
      }
  }
```

  anyRequest().authenticated() is a deny by default approach. Any endpoint we
  add later is protected unless we deliberately open it. That's safer than
  listing what to protect.

  Then the users and password hashing, inside the same class:

```java
      @Bean
      public PasswordEncoder passwordEncoder() {
          return new BCryptPasswordEncoder();
      }

      @Bean
      public UserDetailsService userDetailsService(PasswordEncoder encoder) {
          UserDetails alice = User.withUsername("alice")
                  .password(encoder.encode("alice123")).roles("USER").build();
          UserDetails bob = User.withUsername("bob")
                  .password(encoder.encode("bob123")).roles("USER").build();
          return new InMemoryUserDetailsManager(alice, bob);
      }
  }
```

  Spring Security 7 requires the lambda style shown above. The old .and() chains
  were removed. User is org.springframework.security.core.userdetails.User, not
  your own class.

### Step 3: Record the owner

  Existing data problem: you already have rows without an owner. Adding a NOT 
  NULL column to a table with existing rows fails in Postgres. Since this is
  test data, clear it first:

```bash
docker compose exec postgres psql -U fileupload -d fileupload -c 'TRUNCATE file_metadata;'
```

  Also delete the files in storage-data/ so nothing is orphaned.

  In FileMetadata, add the field and extend the constructor:

```java
@Column(nullable = false, updatable = false)
private String owner;
```

Add String owner as a constructor parameter and set this.owner = owner;. Mark it updatable = false so ownership can't be changed by accident later. Also add a getter if you need one.

In the repository:

```java
Optional<FileMetadata> findByIdAndOwner(UUID id, String owner);
```

Spring Data builds the query from the method name. No SQL needed.

### Step 4: Pass the user through

  In FileController, add a Principal parameter to both endpoints. Spring fills
  it with the logged-in user:

```java
public ResponseEntity<FileUploadResponse> upload(@RequestParam("file")
MultipartFile file, Principal principal) {
    FileUploadResponse response = fileService.upload(file, principal.getName());
    ...
}

public ResponseEntity<Resource> download(@PathVariable UUID id, Principal principal) {
    DownloadedFile file = fileService.download(id, principal.getName());
    ...
}
```

  Principal is java.security.Principal.

  In FileService:
  - upload(MultipartFile file, String owner) passes owner into the FileMetadata
    constructor.
  - download(UUID id, String owner) replaces findById(id) with:

```java
  FileMetadata meta = metadataRepository.findByIdAndOwner(id, owner)
          .orElseThrow(() -> new ResourceNotFoundException("File not found: " +
  id));
```

  We always take the identity from Principal, which Spring Security has already
  verified. We never accept an owner value from the request body or query
  string, because a client could simply claim to be someone else.

### Step 5: Test in Postman

In the Authorization tab choose Basic Auth and enter the username and password.

| Test  | Expected  |
|:----------|:----------|
| GET /api/ping, no auth    | 200 pong    |
| POST /api/files, no auth    | 401    |
| Upload as alice / alice123    | 201    |
| Download that id as alice    | 200    |
| Upload with alice / wrong password    | 401    |
| Download that same id as bob / bob123    | 404    |
| Download with no auth    | 401    |

Also look at the owner column in Postgres for alice's row.

Other points to mention in an interview

- Rate limiting on the upload endpoint, to slow password guessing and upload floods. You built a rate limiter earlier in this repo, so this is where it would plug in.
- Quotas per user, to stop one user filling the disk.
- A 401 from Spring Security doesn't pass through our GlobalExceptionHandler, because it's raised in the filter chain before the controller. It returns Spring's default response. A custom AuthenticationEntryPoint would give it the same JSON format, but that's polish and we can skip it.                          

### Checkpoint 8: Large files, checksums and deduplication

ecap:
- Checkpoint 3–5: upload and download stream through FileController → FileService → StorageService, with metadata in Postgres.
- Checkpoint 6: uploads are validated, and errors share one JSON format.
- Checkpoint 7: HTTP Basic authentication. Each file has an owner, and other users get a 404.

  What we'll do

  1. Make sure large files really are handled safely, and understand where the
     design stops scaling.
  2. Compute a SHA-256 checksum of every upload while it streams to disk.
  3. Use the checksum to deduplicate: if you upload the same bytes twice, we
     keep one copy.

  Design decisions

  1. Large files: we already stream, so what's left? Files.copy(InputStream, 
  Path) and the download InputStreamResource keep memory flat. What remains is
  configuration: the size limits from Checkpoint 3. The honest limits of this
  design are worth saying in an interview:
  - A single multipart POST has no resume. If a 3 GB upload drops at 99%, the
    client starts again.
  - Tomcat writes the upload to a temp file first, so bytes are written twice.
  - Long requests are exposed to proxy and gateway timeouts.

  The production answer is in your diagram: chunked/multipart upload with 
  resume, or presigned URLs so the client uploads straight to S3. We'll note
  this rather than build it, because it's more than a 90-minute exercise.

  2. Compute the checksum while streaming. We wrap the upload stream in a
  DigestInputStream. Bytes pass through the hash on their way to disk, so we
  read the file once and never hold it in memory. The wrapping happens in
  FileService, so StorageService stays unchanged, and a future S3 implementation
  gets this for free.

  3. Deduplicate per user, not globally. Global dedup saves the most space but
  has two problems:
  - A privacy leak: if my upload is instant when someone else already has the
    file, I can learn whether anyone holds a given document.
  - Deleting gets complicated, because several users' rows would share one blob
    and you'd need reference counting.

  Per-user dedup is safe and simple: the same user uploading the same bytes gets
  their existing file back.

  4. Trade-off: store first, then check. With a single streaming pass we only
  know the hash after the bytes are written. A duplicate therefore costs one
  wasted write, which we delete. The alternative is for the client to send its
  checksum in a header first, so the server can skip the upload entirely. That's
  the "instant upload" in Dropbox-style systems. It requires trusting, and
  later verifying, the client's hash, so we'll mention it and move on.

  5. A database unique constraint as the final guard. If two identical uploads
  arrive at the same moment, both may pass the "does it exist?" check. A unique
  constraint on (owner, checksum) lets only one insert succeed. The other gets
  an exception, and we clean up and return the winner. A check in code alone is
  never enough under concurrency.

### Step 1: Raise limits for testing

In application.properties:

```properties
spring.servlet.multipart.max-file-size=1GB
spring.servlet.multipart.max-request-size=1GB
```

### Step 2: Entity, with an existing-data warning

Clear the old rows again, because a new NOT NULL column can't be added over them:

```bash
docker compose exec postgres psql -U fileupload -d fileupload -c 'TRUNCATE file_metadata;'
```
Delete the files in storage-data/ too.

In FileMetadata, add a constraint on the table and a new field:

```java
@Table(name = "file_metadata", uniqueConstraints = @UniqueConstraint(columnNames = {"owner", "checksum"}))

@Column(nullable = false, updatable = false, length = 64)
private String checksum;   // SHA-256 as 64 hex characters
```

Add String checksum to the constructor too, and a getter. Hibernate's ddl-auto=update won't add a constraint to an existing table reliably. If the constraint doesn't appear, drop the table (DROP TABLE file_metadata;) and let Hibernate recreate it. It's test data.

In the repository:

```java
Optional<FileMetadata> findByOwnerAndChecksum(String owner, String checksum);
```

### Step 3: Response flag

Extend the DTO so the controller can tell a new file from a duplicate:

```java
public record FileUploadResponse(UUID id, String originalFilename, long size, FileStatus status, boolean duplicate) {}
```

In the controller, choose the status from that flag:

```java
HttpStatus status = response.duplicate() ? HttpStatus.OK : HttpStatus.CREATED; 
return ResponseEntity.status(status).body(response);
```
  A 200 means "we already had this". A 201 means "we created something".

### Step 4: Hash while storing

  In FileService.upload, after validation, replace the plain store with this:

```java
  MessageDigest digest = newSha256();
  String key;
  try (InputStream in = new DigestInputStream(file.getInputStream(), digest)) {
      key = storageService.store(in);
  }
  String checksum = HexFormat.of().formatHex(digest.digest());
```

  Add a small helper in the same class:

```java
  private static MessageDigest newSha256() {
      try {
          return MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException e) {
          throw new IllegalStateException("SHA-256 is required by the Java 
  spec", e);
      }
  }
```

  digest.digest() must be called after the stream has been fully consumed. store
  copies to the end, so it's complete by then. This try replaces the old
  try-with-resources; you'll need to restructure the surrounding IOException
  handling.

### Step 5: Dedup and the race

  Right after computing the checksum:

```java
  Optional<FileMetadata> existing =
  metadataRepository.findByOwnerAndChecksum(owner, checksum);
  if (existing.isPresent()) {
      storageService.delete(key);              // throw away the redundant copy
      return toResponse(existing.get(), true);
  }
```

  Then save the new row, handling the race:

```java
  try {
      FileMetadata saved = metadataRepository.save(new FileMetadata(filename, key, contentType, file.getSize(), owner, checksum));
      return toResponse(saved, false);
  } catch (DataIntegrityViolationException e) {
      storageService.delete(key);              // lost the race: another request inserted first
      FileMetadata winner = metadataRepository.findByOwnerAndChecksum(owner, checksum).orElseThrow(() -> e);
      return toResponse(winner, true);
  } catch (RuntimeException e) {
      storageService.delete(key);              // any other failure: no orphan file
      throw e;
  }
```

  Order matters: the DataIntegrityViolationException catch must come before the
  generic RuntimeException one, since it's a subclass. toResponse(meta, 
  duplicate) is a tiny private helper that builds the DTO. It removes repeated
  code.

### Step 6: Test

| Test  | Expected  |
|:----------|:----------|
| Upload a.png as alice    | 201    |
| Upload the same file again as alice    | 200, same id, duplicate: true    |
| Upload it as bob    | 201, a different id (per-user dedup)    |
| Upload an edited copy    | 201, new id    |

  Then:
  - storage-data/ should contain one file for alice's two uploads, so the
    duplicate was cleaned up.
  - The checksum column should match your machine's hash: shasum -a 256 a.png.

  A large-file test. Make a 500 MB file that passes our validator (valid .pdf
  signature):

  (printf '%%PDF-1.4\n'; dd if=/dev/zero bs=1m count=500) > big.pdf

  Upload it in Postman. While it runs, watch the app's memory (for example
  IntelliJ's Run window or jconsole). It should stay flat rather than jump by
  500 MB. Then download it and compare shasum -a 256 with the original.

  Here's the whole
  class as it should look after Checkpoint 8, including everything from the
  earlier checkpoints:

```java
  package com.sunbreathingcode.secure_file_upload.service;

  import java.io.IOException;
  import java.io.InputStream;
  import java.io.UncheckedIOException;
  import java.security.DigestInputStream;
  import java.security.MessageDigest;
  import java.security.NoSuchAlgorithmException;
  import java.util.HexFormat;
  import java.util.Optional;
  import java.util.UUID;

  import org.springframework.dao.DataIntegrityViolationException;
  import org.springframework.stereotype.Service;
  import org.springframework.web.multipart.MultipartFile;

  // plus your own imports (use Alt+Enter in IntelliJ): FileMetadata, 
  FileUploadResponse,
  // FileMetadataRepository, StorageService, ResourceNotFoundException

  @Service
  public class FileService {

      private final StorageService storageService;
      private final FileMetadataRepository metadataRepository;
      private final FileValidator fileValidator;

      public FileService(StorageService storageService,
                         FileMetadataRepository metadataRepository,
                         FileValidator fileValidator) {
          this.storageService = storageService;
          this.metadataRepository = metadataRepository;
          this.fileValidator = fileValidator;
      }

      public FileUploadResponse upload(MultipartFile file, String owner) {
          // 1. Validate before touching storage (Checkpoint 6)
          String contentType = fileValidator.validate(file);
          String filename =
  fileValidator.sanitizeFilename(file.getOriginalFilename());

          // 2. Stream to storage while hashing (Checkpoint 8)
          MessageDigest digest = newSha256();
          String key;
          try (InputStream in = new DigestInputStream(file.getInputStream(),
  digest)) {
              key = storageService.store(in);
          } catch (IOException e) {
              throw new UncheckedIOException("Could not read uploaded file", e);
          }
          String checksum = HexFormat.of().formatHex(digest.digest());

          // 3. Dedup check + save. From here on, any failure must delete the 
  stored blob.
          try {
              Optional<FileMetadata> existing =
                      metadataRepository.findByOwnerAndChecksum(owner,
  checksum);
              if (existing.isPresent()) {
                  storageService.delete(key);          // discard the redundant 
  copy
                  return toResponse(existing.get(), true);
              }

              FileMetadata saved = metadataRepository.save(
                      new FileMetadata(filename, key, contentType,
  file.getSize(), owner, checksum));
              return toResponse(saved, false);

          } catch (DataIntegrityViolationException e) {
              // Two identical uploads raced; the unique (owner, checksum) 
  constraint let one win
              storageService.delete(key);
              FileMetadata winner =
  metadataRepository.findByOwnerAndChecksum(owner, checksum)
                      .orElseThrow(() -> e);
              return toResponse(winner, true);

          } catch (RuntimeException e) {
              storageService.delete(key);              // no orphan files on any
  other failure
              throw e;
          }
      }

      public DownloadedFile download(UUID id, String owner) {
          FileMetadata meta = metadataRepository.findByIdAndOwner(id, owner)
                  .orElseThrow(() -> new ResourceNotFoundException("File not 
  found: " + id));
          InputStream content = storageService.load(meta.getStorageKey());
          return new DownloadedFile(meta, content);
      }

      // ---- helpers ----

      private FileUploadResponse toResponse(FileMetadata meta, boolean
  duplicate) {
          return new FileUploadResponse(
                  meta.getId(),
                  meta.getOriginalFilename(),
                  meta.getSize(),
                  meta.getStatus(),
                  duplicate);
      }

      private static MessageDigest newSha256() {
          try {
              return MessageDigest.getInstance("SHA-256");
          } catch (NoSuchAlgorithmException e) {
              throw new IllegalStateException("SHA-256 is required by the Java 
  spec", e);
          }
      }
  }
```

  How it flows

  1. Validate. This rejects bad files before any disk write.
  2. Store and hash in one pass. DigestInputStream computes the SHA-256 as the
     bytes stream to disk. digest.digest() is called only after store has read
     to the end.
  3. Check for a duplicate. If the same owner already has this checksum, we
     delete the new blob and return the existing file with duplicate = true. The
     controller turns that into a 200.
  4. Save the new row. The catch blocks clean up, and the order matters:
     - DataIntegrityViolationException means a concurrent upload won the race on
       the unique constraint, so we return the winner.
     - Any other RuntimeException deletes the blob and rethrows, which means no
       orphan files.

  Two things to double-check

  - Constructor order. I wrote new FileMetadata(filename, key, contentType, 
    size, owner, checksum). Your constructor's parameter order may differ,
    depending on where you added owner and checksum. Match the call to your
    constructor, or the other way round. Two String parameters swapped would
    still compile, so check carefully.
  - No @Transactional on upload. Don't add it. save() has its own transaction
    and commits inside the try, so a constraint violation is thrown where our
    catch can see it. With an outer transaction the error would only appear at
    commit time, after our catch blocks. It would also be wrong to hold a
    database transaction open for the whole upload.

  download is unchanged since Checkpoint 7. I included it so the file is
  complete. The controller needs no new changes beyond the status line (200 vs
  201) from Checkpoint 8.

## Checkpoint 9: Async processing with @Async

  Recap:
  - Checkpoint 6: uploads are validated and errors are consistent.
  - Checkpoint 7: HTTP Basic auth plus per-owner access.
  - Checkpoint 8: SHA-256 checksum, per-user dedup, and orphan-file cleanup.
    Every new file is saved with status PENDING.

  What we'll do

  After the upload response goes back to the client, a background worker scans
  the file and moves it from PENDING to AVAILABLE or REJECTED. Downloads will
  only be allowed for AVAILABLE files. This is the "Enqueue after upload → Queue
  → Virus scanning" part of your diagram.

  Design decisions

  1. Why async at all? Scanning, thumbnails and OCR can take seconds or minutes.
  Doing them inside the upload request would hold the client and a server
  thread. Instead we respond right away with PENDING, and the client checks
  status later.

  2. Publish an event, don't call the scanner directly. FileService will publish
  a FileUploadedEvent(fileId), and a separate listener reacts to it. The upload
  code doesn't know who processes the event. In the Kafka checkpoint we'll
  replace "publish event" with "send to topic" and "listener" with "Kafka
  consumer", with almost no other changes.

  3. A bounded thread pool. Spring's default executor has an unbounded queue, so
  a burst of uploads can pile up work until memory runs out. We'll define a
  small pool with a queue limit of 100. When it's full, CallerRunsPolicy makes
  the upload thread run the scan itself. That slows new uploads, which is
  natural backpressure. The alternative, dropping the event, would leave files
  PENDING forever.

  4. The weakness of @Async, and why Kafka comes next. The in-memory queue is
  not durable. If the app crashes with 50 events waiting, they're lost and those
  files stay PENDING forever. We'll add a small scheduled sweeper that
  re-publishes old PENDING files. That's a good interview point: it shows
  exactly what a durable broker like Kafka gives you for free.

  5. Idempotent processing. The listener only acts on files still in PENDING. If
  the same event runs twice (the sweeper, or Kafka's at-least-once delivery
  later), the second run does nothing.

  6. Stub scanner behind an interface. VirusScanner is an interface, so ClamAV
  can replace our stub later. The stub looks for the harmless industry-standard
  EICAR test string, so we can demonstrate a rejection without real malware.

### Step 1: Executor config

  config/AsyncConfig.java:

```java
  @Configuration
  @EnableAsync
  @EnableScheduling
  public class AsyncConfig {

      @Bean(name = "fileProcessingExecutor")
      public ThreadPoolTaskExecutor fileProcessingExecutor() {
          ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
          executor.setCorePoolSize(2);
          executor.setMaxPoolSize(4);
          executor.setQueueCapacity(100);
          executor.setThreadNamePrefix("file-proc-");
          executor.setRejectedExecutionHandler(new
  ThreadPoolExecutor.CallerRunsPolicy());
          return executor;
      }
  }
```

  Gotcha: the pool only grows beyond corePoolSize (2) once the queue (100) is
  full. That's how Java's ThreadPoolExecutor works, so maxPoolSize rarely
  matters with a big queue.

### Step 2: The event

  event/FileUploadedEvent.java:

```java
public record FileUploadedEvent(UUID fileId) {}
```

  We send only the id, not the entity. The listener re-reads the row, so it sees
  the current state, and the message stays tiny. That's also the right shape
  for a Kafka message later.

### Step 3: Scanner interface and stub

  service/VirusScanner.java:

```java
  public interface VirusScanner {
      boolean isClean(InputStream content) throws IOException;
  }
```

  service/StubVirusScanner.java:

```java
  @Component
  public class StubVirusScanner implements VirusScanner {

      private static final String EICAR =

  "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";

      @Override
      public boolean isClean(InputStream content) throws IOException {
          byte[] head = content.readNBytes(1024 * 1024);   // stub: first 1 MB 
  only
          return !new String(head, StandardCharsets.ISO_8859_1).contains(EICAR);
      }
  }
```

  This is a stub: it only inspects the first 1 MB. A real scanner such as ClamAV
  streams the whole file to a scanner daemon. It reads a bounded amount so the
  stub can't use unbounded memory on a big file.

### Step 4: Entity and repository

  In FileMetadata, add explicit transitions instead of a general setStatus:

```java
  public void markAvailable() { this.status = FileStatus.AVAILABLE; }
  public void markRejected()  { this.status = FileStatus.REJECTED; }
```
  Naming the transitions makes the allowed state changes obvious. Add a getter
  for status if you don't have one.

  In the repository, for the sweeper (Step 8):

```java
  List<FileMetadata> findByStatusAndCreatedAtBefore(FileStatus status, Instant
  cutoff);
```

### Step 5: The listener

  service/FileProcessingListener.java:

```java
  @Component
  public class FileProcessingListener {

      private static final Logger log =
  LoggerFactory.getLogger(FileProcessingListener.class);

      private final FileMetadataRepository metadataRepository;
      private final StorageService storageService;
      private final VirusScanner virusScanner;

      public FileProcessingListener(FileMetadataRepository metadataRepository,
                                    StorageService storageService,
                                    VirusScanner virusScanner) {
          this.metadataRepository = metadataRepository;
          this.storageService = storageService;
          this.virusScanner = virusScanner;
      }

      @Async("fileProcessingExecutor")
      @EventListener
      public void onFileUploaded(FileUploadedEvent event) {
          FileMetadata meta =
  metadataRepository.findById(event.fileId()).orElse(null);
          if (meta == null || meta.getStatus() != FileStatus.PENDING) {
              return;                                   // idempotent: already 
  handled
          }
          try (InputStream in = storageService.load(meta.getStorageKey())) {
              if (virusScanner.isClean(in)) {
                  meta.markAvailable();
              } else {
                  meta.markRejected();
                  log.warn("File {} rejected by scanner", meta.getId());
              }
          } catch (IOException | RuntimeException e) {
              log.error("Scan failed for file {}; leaving it PENDING",
  event.fileId(), e);
              return;                                   // sweeper will retry
          }
          metadataRepository.save(meta);
          if (meta.getStatus() == FileStatus.REJECTED) {
              storageService.delete(meta.getStorageKey());   // don't keep 
  infected bytes
          }
      }
  }
```

  - The scan runs without a database transaction. A slow scan must not hold a DB
    connection.
  - If scanning itself fails, the file stays PENDING for the sweeper to retry.
    We don't mark it REJECTED, because "the scanner crashed" doesn't mean "the
    file is bad".
  - This runs on a file-proc-N thread, not the HTTP thread. Check the thread
    name in the logs.

### Step 6: Publish from FileService

  Add ApplicationEventPublisher as a new constructor dependency, plus a logger.
  After saving a new file (not the duplicate branch), publish:

```java
  FileMetadata saved = metadataRepository.save(
          new FileMetadata(filename, key, contentType, file.getSize(), owner,
  checksum));
  publishScanRequest(saved.getId());
  return toResponse(saved, false);
```

  And the helper:

```java
  private void publishScanRequest(UUID fileId) {
      try {
          eventPublisher.publishEvent(new FileUploadedEvent(fileId));
      } catch (RuntimeException e) {
          // The row is already committed, so don't let this trigger the blob 
  cleanup below.
          log.warn("Could not enqueue scan for {}; sweeper will retry", fileId,
  e);
      }
  }
```

  Why the try/catch: our upload method's outer catch (RuntimeException) deletes
  the blob. If publishing threw, we'd delete the file bytes while the DB row
  already exists. That's a corrupt state. Failing to enqueue must be a
  non-event, because the sweeper recovers it.

### Step 7: Only serve AVAILABLE files, and add a status endpoint

  New exception:

```java
  public class FileNotAvailableException extends RuntimeException {
      public FileNotAvailableException(String message) { super(message); }
  }
```

  In GlobalExceptionHandler, map it to 409 Conflict:

```java
  @ExceptionHandler(FileNotAvailableException.class)
  public ProblemDetail handleNotAvailable(FileNotAvailableException ex) {
      return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
  ex.getMessage());
  }
```

  In FileService.download, right after finding the metadata and before opening
  the stream:

```java
  if (meta.getStatus() != FileStatus.AVAILABLE) {
      throw new FileNotAvailableException("File is not available (status: " +
  meta.getStatus() + ")");
  }
```

  Clients need a way to see progress. Add a tiny DTO and a service method:

```java
  public record FileStatusResponse(UUID id, FileStatus status) {}
```
```java
  public FileStatusResponse getStatus(UUID id, String owner) {
      FileMetadata meta = metadataRepository.findByIdAndOwner(id, owner)
              .orElseThrow(() -> new ResourceNotFoundException("File not found: 
  " + id));
      return new FileStatusResponse(meta.getId(), meta.getStatus());
  }
```

  And in FileController:

```java
  @GetMapping("/{id}/status")
  public FileStatusResponse status(@PathVariable UUID id, Principal principal) {
      return fileService.getStatus(id, principal.getName());
  }
```

  Polling /status is the simplest pattern. Alternatives are webhooks or
  server-sent events, which are more work.

### Step 8: The sweeper (crash recovery)

  service/PendingFileSweeper.java:

```java
  @Component
  public class PendingFileSweeper {

      private final FileMetadataRepository metadataRepository;
      private final ApplicationEventPublisher eventPublisher;

      public PendingFileSweeper(FileMetadataRepository metadataRepository,
                                ApplicationEventPublisher eventPublisher) {
          this.metadataRepository = metadataRepository;
          this.eventPublisher = eventPublisher;
      }

      @Scheduled(fixedDelay = 60_000)
      public void rescanStuckFiles() {
          Instant cutoff = Instant.now().minus(Duration.ofMinutes(2));
          metadataRepository.findByStatusAndCreatedAtBefore(FileStatus.PENDING,
  cutoff)
                  .forEach(f -> eventPublisher.publishEvent(new
  FileUploadedEvent(f.getId())));
      }
  }
```

  Every minute it re-publishes files stuck as PENDING for over 2 minutes.
  Re-scanning something already in flight is harmless because of the idempotency
  check. In production you'd page through the results instead of loading them
  all at once.

### Step 9: Test it

  Make a test file that the stub will reject. It's a PDF that carries the EICAR
  string:

  printf '%%PDF-1.4\n' > eicar.pdf
  printf '%s'
  'X5O!P%@AP[4\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*' >>
  eicar.pdf

| Test  | Expected  |
|:----------|:----------|
| Upload a normal PDF    | 201 with status: PENDING    |
| GET /api/files/{id}/status a moment later    | AVAILABLE    |
| Download it    | 200    |
| Upload eicar.pdf    | 201 PENDING, then status becomes REJECTED    |
| Download the rejected file    | 409    |
| storage-data/ after the rejection    | the rejected file's blob is gone    |

  To actually see PENDING, the stub scans too quickly. Temporarily add
  Thread.sleep(10_000); at the top of onFileUploaded (inside a try/catch for
  InterruptedException). Upload and immediately try a download. You should get a
  409 for about 10 seconds, then 200. Remove the sleep afterwards.

  Crash recovery test: with the sleep in place, upload, then stop the app
  mid-wait and restart it. About a minute later the sweeper should pick the file
  up and it should become AVAILABLE.

  Also check the console to confirm the scan ran on a file-proc-1 thread, not
  http-nio-....

## Checkpoint 10: Replace @Async with Kafka

  Recap:
  - Checkpoint 8: each new file is saved as PENDING with a checksum.
  - Checkpoint 9: after saving, FileService publishes a FileUploadedEvent. An
    @Async @EventListener scans the file and sets AVAILABLE or REJECTED. A
    sweeper recovers events lost in a crash, because the in-memory queue isn't
    durable.

  What we'll do

  Put a real message broker between the upload and the scan. FileService will
  send the file id to a Kafka topic, and a Kafka consumer will do the scanning.

  Design decisions

  1. What Kafka gives us that @Async didn't.
  - Durability: messages are written to disk on the broker. If the app dies
    mid-scan, the message is delivered again after restart. The sweeper becomes
    a safety net, not the main recovery path.
  - Scale-out: a topic has partitions, and consumers in one consumer group share
    them. Running three app instances splits the scanning between them.
  - Fan-out: in your diagram, one upload triggers virus scan, thumbnails, OCR
    and so on. Each can be its own consumer group reading the same topic
    independently. We'll build only the scanner, but this is the real
    architectural payoff.

  2. A fair caveat for interviews. Our workload is really a task queue ("do this
  job once"). SQS or RabbitMQ fit that more naturally, and SQS is the obvious
  choice on AWS. Kafka earns its place with replay and multiple independent
  consumers. Be ready to say why you picked it.

  3. The message is just the file id (a plain string). The consumer re-reads the
  row from the DB, as in Checkpoint 9. Kafka's JSON serializers add
  configuration complexity (Boot 4 uses a new Jackson version) for no gain here.
  In production you'd use a versioned schema (Avro or JSON Schema) as the
  format evolves.

  4. Message key = file id. Messages with the same key always go to the same
  partition, so all events for one file stay in order. It also spreads different
  files evenly across partitions.

  5. At-least-once delivery. Kafka may redeliver a message, for example after a
  crash. Our listener already ignores any file that isn't PENDING, so it's
  idempotent. That check is what makes at-least-once safe.

  6. The dual-write problem. We write to Postgres, then to Kafka. A crash
  between them loses the message, and the file stays PENDING. Our sweeper
  repairs this. The textbook fix is the transactional outbox pattern: write the
  message to an outbox table in the same DB transaction, and have a relay
  publish it. That's worth naming in an interview, but it's out of scope here.

  ### Step 1: Kafka in docker-compose.yml

  Add a second service next to postgres:

```yaml
kafka:
  image: apache/kafka:3.9.0
  ports:
    - "9092:9092"
```

  This official image runs a single-node Kafka in KRaft mode, which needs no
  ZooKeeper. Its defaults already advertise localhost:9092, which suits an app
  running on your machine. Start it with docker compose up -d kafka. If port
  9092 is taken by another project, tell me and we'll change it.

  Heads-up for Checkpoint 11: when the app itself runs in a container it can't
  reach Kafka at localhost, so we'll adjust the advertised listeners then.

  ### Step 2: Dependency and config

  In pom.xml:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-kafka</artifactId>
</dependency>
```

  Reload Maven. Add to application.properties:

```properties
spring.kafka.bootstrap-servers=localhost:9092
spring.kafka.producer.acks=all
spring.kafka.producer.properties.max.block.ms=3000
spring.kafka.consumer.group-id=file-processor
spring.kafka.consumer.auto-offset-reset=earliest
```

  - acks=all: the broker confirms a write only after all in-sync replicas have
    it. This is the safe setting.
  - max.block.ms=3000: by default, if Kafka is down, send() can block the
    calling thread for 60 seconds, which would freeze upload requests. We cap it
    at 3 seconds.
  - auto-offset-reset=earliest: a brand-new consumer group starts from the
    beginning of the topic instead of skipping messages sent before it first
    connected.

### Step 3: Create the topic

  In config/KafkaConfig.java:

```java
@Configuration
public class KafkaConfig {

    @Bean
    public NewTopic fileUploadedTopic() {
        return TopicBuilder.name(FileUploadedProducer.TOPIC)
                .partitions(3)
                .replicas(1)
                .build();
    }
}
```

  Spring Boot's KafkaAdmin creates the topic at startup if it's missing. Three
  partitions allow up to three consumers to work in parallel. replicas(1) is
  only because we have a single broker. Production would use 3.

### Step 4: The producer

  service/FileUploadedProducer.java:

```java
  @Component
  public class FileUploadedProducer {

      public static final String TOPIC = "file.uploaded";

      private static final Logger log =
  LoggerFactory.getLogger(FileUploadedProducer.class);

      private final KafkaTemplate<String, String> kafkaTemplate;

      public FileUploadedProducer(KafkaTemplate<String, String> kafkaTemplate) {
          this.kafkaTemplate = kafkaTemplate;
      }

      public void send(UUID fileId) {
          String id = fileId.toString();
          kafkaTemplate.send(TOPIC, id, id).whenComplete((result, ex) -> {
              if (ex != null) {
                  log.warn("Could not publish scan request for {}; sweeper will 
  retry", id, ex);
              }
          });
      }
  }
```

  send returns immediately with a future, because Kafka batches and sends on a
  background thread. The callback logs failures that happen later, and the
  sweeper covers those. The arguments are (topic, key, value).

### Step 5: Switch FileService to the producer

  - Replace the ApplicationEventPublisher constructor parameter and field with
    FileUploadedProducer.
  - Update the helper from Checkpoint 9:

```java
private void publishScanRequest(UUID fileId) {
    try {
        uploadedProducer.send(fileId);
    } catch (RuntimeException e) {
        log.warn("Could not enqueue scan for {}; sweeper will retry", fileId, e);
    }
}
```

  The try/catch is still needed. send can throw synchronously, for example when
  metadata can't be fetched within max.block.ms. That must not make the upload's
  blob-cleanup catch delete bytes for a row that is already committed.

### Step 6: Switch the listener to Kafka

  In FileProcessingListener, replace the annotations and the parameter, and keep
  the body:

```java
@KafkaListener(topics = FileUploadedProducer.TOPIC)
public void onFileUploaded(String fileId) {
    UUID id;
    try {
        id = UUID.fromString(fileId);
    } catch (IllegalArgumentException e) {
        log.error("Ignoring malformed message: {}", fileId);
        return;                                   // a "poison message" must not loop forever
    }
    FileMetadata meta = metadataRepository.findById(id).orElse(null);
    // ... the rest is unchanged, but use `id` where it said `event.fileId()`
}
```

  The group id comes from spring.kafka.consumer.group-id. Spring Kafka
  acknowledges the message only after this method returns, which is how
  redelivery after a crash works.

### Step 7: Update the sweeper

  In PendingFileSweeper, replace the ApplicationEventPublisher with
  FileUploadedProducer, and change the loop to .forEach(f -> 
  producer.send(f.getId())).

###  Step 8: Clean up

  - Delete FileUploadedEvent.
  - In AsyncConfig, delete the executor bean and @EnableAsync, because Kafka's
    consumer thread now does the work. Keep @EnableScheduling for the sweeper.
  - Remove the unused @Async/@EventListener imports.

### Step 9: Test

  Start Postgres and Kafka, then the app.

  1. Topic exists:
  docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server
  localhost:9092 --list
     You should see file.uploaded.
  2. Watch messages. In a second terminal:
```bash
  docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
    --bootstrap-server localhost:9092 --topic file.uploaded --from-beginning \
    --property print.key=true
```
  3. Normal flow. Upload a PDF. You should see id  id in that terminal, and
     /status should become AVAILABLE. The scanner log line should show a Kafka
     listener thread name (...KafkaListenerEndpointContainer#0-0-C-1) instead of
     file-proc-1.
  4. EICAR file → REJECTED, same as before.
  5. Durability. Add Thread.sleep(10_000) to the listener again. Upload, then
     stop the app during the sleep. Restart it. The file should be processed
     again within seconds to a minute from Kafka redelivery. In Checkpoint 9 the
     same test needed the sweeper and over 2 minutes.
  6. Broker outage. Run docker compose stop kafka and upload a PDF. You should
     get a 201 after about 3 seconds, and the file should stay PENDING. Then run
     docker compose start kafka. Within a couple of minutes the sweeper
     republishes it and it becomes AVAILABLE.

  Remember to remove the sleep afterwards.
