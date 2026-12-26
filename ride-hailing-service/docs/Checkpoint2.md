# Checkpoint 2: Driver location ingestion

**What we build and why:** an endpoint, `POST /drivers/{id}/location`, that checks the coordinates and saves the driver's latest position in Redis. We use Redis because a position is short-lived data that changes every few seconds. Redis can also answer "who is near this point?", which checkpoint 3 needs.

## Recap
- Postgres and Redis run in Docker, and Flyway created the `trip` table.
- The app starts clean with `ddl-auto=validate`, and a `Clock` bean exists. Nothing uses it yet.
- `Trip` and `TripStatus` exist. The controller, service and DTO packages are still empty.

## What we'll do
1. Add the Redis, validation and Testcontainers dependencies, and the Redis settings.
2. Create the request DTO with validation rules, and an error handler that returns 400.
3. Create `DriverLocationService`, which writes to Redis GEO and records `lastSeen`.
4. Create `DriverLocationController`.
5. Write one base class that starts a throw-away Redis, and tests for the service and controller. Then run it.

## Design decisions

Some terms first:
- **Redis:** a very fast database that keeps data in memory. It is a key-value store, so you save and read values by name.
- **Sorted set:** a Redis collection of unique members, each with a number called a *score*, kept ordered by score.
- **Geohash:** one number that encodes a latitude and longitude, so nearby places get nearby numbers.
- **Redis GEO:** commands (`GEOADD`, `GEOSEARCH`, and so on) that store the geohash as the score in a sorted set. GEO has no data type of its own. `TYPE` on a GEO key says `zset`.
- **DTO (data transfer object):** a plain class that carries data in or out of the API. A Java **record** is a short, immutable data class, much like a Swift `struct`.

| Decision                                                                      | Alternative                                                  | Why this one                                                                                                                                                                                                                                  | Trade-off                                                                                                                                 |
| ----------------------------------------------------------------------------- | ------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| Live position in **Redis GEO**                                                | A Postgres table, or Postgres with PostGIS (geo extension)   | A driver sends a position every few seconds, and only the latest matters. Redis overwrites a value in memory in microseconds and has a built-in radius search. Postgres would handle many updates per second, and each would be a disk write. | Redis is not durable, so a restart loses positions. That's acceptable because drivers resend within seconds. There's no location history. |
| `lastSeen` in a **Redis hash** (`drivers:lastSeen`, driver id → epoch millis) | A separate key per driver with a 30-second TTL (auto-expire) | We compare against our injected `Clock`, so tests can fake time. A TTL uses Redis's own clock, which we can't control in tests.                                                                                                               | Old hash entries are never removed automatically. A cleanup is left for later.                                                            |
| `lastSeen` from the **server clock**                                          | A timestamp sent by the phone                                | Phone clocks are wrong or can be faked.                                                                                                                                                                                                       | Network delay counts as "fresh". For 30 seconds that doesn't matter.                                                                      |
| **Two commands**, not atomic                                                  | MULTI/EXEC transaction or Lua script                         | If we crash between them, the state is still safe. A driver in GEO with no `lastSeen` counts as stale, so nobody matches them.                                                                                                                | A rare half-written update. A script would be more code for no real gain here.                                                            |
| Validate lat in **±85.05112878**, not ±90                                     | The usual ±90                                                | Redis GEO rejects latitudes beyond 85.05112878 with an error. If we allowed ±90, a latitude of 89 would pass validation and then give a 500.                                                                                                  | The poles are unsupported, which doesn't matter for cars.                                                                                 |
| DTO fields as `Double`, not `double`                                          | Primitive `double`                                           | A missing field becomes `null`, so `@NotNull` can reject it. A primitive silently becomes 0.0, which means a driver in the ocean at 0,0.                                                                                                      | A tiny bit of boxing.                                                                                                                     |
| `StringRedisTemplate`                                                         | `RedisTemplate<String,Object>`                               | Everything is a plain string you can read in `redis-cli`. The default `RedisTemplate` stores Java-serialized bytes (`\xac\xed...`).                                                                                                           | Strings only. Fine for us.                                                                                                                |
| Return **204 No Content**                                                     | 200 with a body                                              | There is nothing useful to send back.                                                                                                                                                                                                         | None.                                                                                                                                     |

**iOS comparison:** the driver app's `CLLocationManager` fires `didUpdateLocations` every few seconds. Each callback becomes one of these POSTs. Beware that `CLLocationCoordinate2D` is (latitude, longitude), but Redis wants **longitude first**.

**Dependencies:** all four were in the approved map's checkpoint 2 line (data-redis, validation, Testcontainers). I added nothing else. I checked your local Maven repo, and Testcontainers 2.0.5 and Boot 4.2.1's Redis support are there.

## Predict first
**Answer these three before you run anything:**
1. A driver sends the same valid update twice. How many entries for that driver end up in `drivers:geo`: one or two?
2. What HTTP status do you expect for a valid update, and what for `"lat": 200`?
3. Redis `GEOADD` takes the arguments as (latitude, longitude) or (longitude, latitude)? Guess if you're unsure.

## Steps

### Step 1: dependencies and settings

Add to `<dependencies>` in `pom.xml`:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-validation</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-testcontainers</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>testcontainers-junit-jupiter</artifactId>
    <scope>test</scope>
</dependency>
```

Add to `application.properties`:

```properties
spring.data.redis.host=localhost
spring.data.redis.port=6379
```

### Step 2: DTO, validation and error handler

**Mini example for Bean Validation** (not project code). Rules go on the fields as annotations, and `@Valid` tells Spring to check them before your method runs. A failed check throws `MethodArgumentNotValidException`.

```java
record Temperature(@NotNull @DecimalMin("-90") @DecimalMax("60") Double celsius) {}

@PostMapping("/temperature")
void save(@Valid @RequestBody Temperature body) { ... } // 400 if celsius is missing or out of range
```

`dto/LocationUpdateRequest.java`:

```java
package com.sunbreathingcode.ride_hailing_service.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

public record LocationUpdateRequest(
        // Redis GEO only accepts latitudes up to 85.05112878
        @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
        @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
) {}
```

**Mini example for `@RestControllerAdvice`** (not project code). It is one class that catches exceptions thrown by any controller and turns them into HTTP responses:

```java
@RestControllerAdvice
class Handler {
    @ExceptionHandler(IllegalStateException.class)
    ProblemDetail onState(IllegalStateException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage()); // 409
    }
}
```

`ProblemDetail` is Spring's built-in standard error body (RFC 7807). We use it again for 409 in checkpoint 5.

`exception/ApiExceptionHandler.java`:

```java
package com.sunbreathingcode.ride_hailing_service.exception;

import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidation(MethodArgumentNotValidException ex) {
        // Example detail: "lat must be less than or equal to 85.05112878"
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
    }
}
```

### Step 3: the service

**Mini example for Redis GEO** (type these in `redis-cli`, with a throw-away key). **Longitude comes first:**

```
GEOADD cafes 77.5946 12.9716 "cafe-a"
GEOADD cafes 77.6101 12.9352 "cafe-b"
GEODIST cafes cafe-a cafe-b km       # about 4 km
GEOPOS cafes cafe-a                  # the position, slightly rounded
TYPE cafes                           # zset
GEOADD cafes 77.0 12.0 "cafe-a"      # same name again = it MOVES, no duplicate
```

Adding an existing member moves it. Databases call this an **upsert** (update or insert). That is why one driver always has exactly one position.

**Mini example for `StringRedisTemplate`** (not project code). This is Spring's helper for talking to Redis, and **constructor injection** means Spring passes the objects you need as constructor arguments:

```java
@Service
class Demo {
    private final StringRedisTemplate redis;
    Demo(StringRedisTemplate redis) { this.redis = redis; }  // Spring supplies it

    void run() {
        redis.opsForValue().set("greeting", "hello");        // plain key/value
        redis.opsForHash().put("ages", "ann", "31");         // hash = a map inside one key
        redis.opsForGeo().add("cafes", new Point(77.59, 12.97), "cafe-a"); // x = lng, y = lat
    }
}
```

`service/DriverLocationService.java`:

```java
package com.sunbreathingcode.ride_hailing_service.service;

import java.time.Clock;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class DriverLocationService {

    public static final String GEO_KEY = "drivers:geo";
    public static final String LAST_SEEN_KEY = "drivers:lastSeen";

    private final StringRedisTemplate redis;
    private final Clock clock;

    public DriverLocationService(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public void updateLocation(String driverId, double lat, double lng) {
        // Point(x, y): x is LONGITUDE, y is LATITUDE. Redis wants longitude first.
        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), driverId);

        // Server time, not phone time. Checkpoint 3 compares this with the Clock to detect stale drivers.
        redis.opsForHash().put(LAST_SEEN_KEY, driverId, String.valueOf(clock.millis()));
    }
}
```

### Step 4: the controller

`controller/DriverLocationController.java`:

```java
package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.dto.LocationUpdateRequest;
import com.sunbreathingcode.ride_hailing_service.service.DriverLocationService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/drivers")
public class DriverLocationController {

    private final DriverLocationService service;

    public DriverLocationController(DriverLocationService service) {
        this.service = service;
    }

    @PostMapping("/{driverId}/location")
    @ResponseStatus(HttpStatus.NO_CONTENT) // 204: success, nothing to send back
    public void updateLocation(@PathVariable String driverId,
                               @Valid @RequestBody LocationUpdateRequest request) {
        service.updateLocation(driverId, request.lat(), request.lng());
    }
}
```

### Step 5: tests, then run

**Mini example for Testcontainers** (not project code). It starts a real Docker container for the test and stops it afterwards. The container's port is random, so nothing clashes with your dev Redis:

```java
@Testcontainers
class DemoTest {
    @Container
    static GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    @Test
    void works() {
        int port = redis.getMappedPort(6379);   // e.g. 54321, chosen by Docker
    }
}
```

In our tests, `@ServiceConnection` tells Spring Boot: "point Redis settings at this container". It replaces `spring.data.redis.port`.

`src/test/java/com/sunbreathingcode/ride_hailing_service/AbstractRedisIntegrationTest.java`:

```java
package com.sunbreathingcode.ride_hailing_service;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

// Base class: every integration test that needs Redis extends this.
@SpringBootTest
@Testcontainers
public abstract class AbstractRedisIntegrationTest {

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);
}
```

`src/test/java/com/sunbreathingcode/ride_hailing_service/service/DriverLocationServiceTest.java`:

```java
package com.sunbreathingcode.ride_hailing_service.service;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;

class DriverLocationServiceTest extends AbstractRedisIntegrationTest {

    @Autowired private DriverLocationService service;
    @Autowired private StringRedisTemplate redis;
    @Autowired private Clock clock;

    @BeforeEach
    void cleanRedis() {
        redis.delete(List.of(GEO_KEY, LAST_SEEN_KEY));
    }

    @Test
    void storesPositionAndLastSeen() {
        service.updateLocation("driver-1", 12.9716, 77.5946);

        Point stored = redis.opsForGeo().position(GEO_KEY, "driver-1").get(0);
        // Redis rounds slightly (about 0.6 m), so compare with a tolerance
        assertThat(stored.getX()).isCloseTo(77.5946, within(0.0001)); // X = longitude
        assertThat(stored.getY()).isCloseTo(12.9716, within(0.0001)); // Y = latitude

        long lastSeen = Long.parseLong((String) redis.opsForHash().get(LAST_SEEN_KEY, "driver-1"));
        assertThat(lastSeen).isCloseTo(clock.millis(), within(5_000L));
    }

    @Test
    void secondUpdateMovesTheDriverInsteadOfAddingAnother() {
        service.updateLocation("driver-1", 12.9716, 77.5946);
        service.updateLocation("driver-1", 12.9352, 77.6101);

        assertThat(redis.opsForZSet().size(GEO_KEY)).isEqualTo(1L); // still one member
        Point stored = redis.opsForGeo().position(GEO_KEY, "driver-1").get(0);
        assertThat(stored.getY()).isCloseTo(12.9352, within(0.0001));
    }
}
```

`src/test/java/com/sunbreathingcode/ride_hailing_service/controller/DriverLocationControllerTest.java`:

```java
package com.sunbreathingcode.ride_hailing_service.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@AutoConfigureMockMvc // lets us call controllers in-memory, with no real HTTP port
class DriverLocationControllerTest extends AbstractRedisIntegrationTest {

    @Autowired private MockMvc mockMvc;

    private ResultActions sendLocation(String json) throws Exception {
        return mockMvc.perform(post("/drivers/driver-1/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    @Test
    void validLocationReturns204() throws Exception {
        sendLocation("{\"lat\":12.9716,\"lng\":77.5946}").andExpect(status().isNoContent());
    }

    @Test
    void latitudeOutOfRangeReturns400() throws Exception {
        sendLocation("{\"lat\":200,\"lng\":77.5946}").andExpect(status().isBadRequest());
    }

    @Test
    void latitudeBeyondRedisLimitReturns400() throws Exception {
        sendLocation("{\"lat\":89,\"lng\":77.5946}").andExpect(status().isBadRequest());
    }

    @Test
    void missingLongitudeReturns400() throws Exception {
        sendLocation("{\"lat\":12.9716}").andExpect(status().isBadRequest());
    }
}
```

Run:

```bash
docker compose up -d                 # Postgres must be up: the app still needs it until checkpoint 4
./mvnw test                          # Testcontainers starts its own temporary Redis
./mvnw spring-boot:run               # in a second terminal, uses the compose Redis on 6379
```

Then try it (a third terminal):

```bash
curl -i -X POST localhost:8080/drivers/driver-1/location \
  -H 'Content-Type: application/json' -d '{"lat":12.9716,"lng":77.5946}'

curl -i -X POST localhost:8080/drivers/driver-1/location \
  -H 'Content-Type: application/json' -d '{"lat":200,"lng":77.5946}'

curl -i -X POST localhost:8080/drivers/driver-1/location \
  -H 'Content-Type: application/json' -d '{"lat":12.9716}'
```

## Verify

| Check                | Command                                                                               | Expected                                                                    |
| -------------------- | ------------------------------------------------------------------------------------- | --------------------------------------------------------------------------- |
| Tests                | `./mvnw test`                                                                         | 7 tests (1 old + 2 + 4), 0 failures                                         |
| Valid update         | first `curl`                                                                          | `HTTP/1.1 204`, no body                                                     |
| Latitude 200         | second `curl`                                                                         | `400`, JSON with `"detail":"lat must be less than or equal to 85.05112878"` |
| Missing longitude    | third `curl`                                                                          | `400`, `detail` says `lng must not be null`                                 |
| Stored position      | `docker exec ride-redis redis-cli GEOPOS drivers:geo driver-1`                        | about `77.5946` and `12.9716`                                               |
| Last seen            | `docker exec ride-redis redis-cli HGET drivers:lastSeen driver-1`                     | a 13-digit number (epoch millis)                                            |
| It is a sorted set   | `docker exec ride-redis redis-cli TYPE drivers:geo`                                   | `zset`                                                                      |
| One entry per driver | run the first `curl` again, then `docker exec ride-redis redis-cli ZCARD drivers:geo` | `1`                                                                         |

## Experiment (2 minutes): two traps of GEO
Run these against the dev Redis, with `driver-1` already stored from the curl above:

```bash
docker exec ride-redis redis-cli GEOADD drivers:geo 12.9716 77.5946 swapped
docker exec ride-redis redis-cli GEODIST drivers:geo driver-1 swapped km
docker exec ride-redis redis-cli GEOADD drivers:geo 10 89 polar
docker exec ride-redis redis-cli ZREM drivers:geo swapped
```

- **Trap 1 (silent):** the first command swaps the order. Redis accepts it without complaint, because 77.59 is a valid latitude. The second command shows the "driver" thousands of kilometres from `driver-1`. Nothing warns you. Only a test catches this, which is why `storesPositionAndLastSeen` checks X and Y.
- **Trap 2 (loud):** latitude 89 is a real place, but Redis answers with `invalid longitude,latitude pair`. That is why our validation stops at 85.05112878.
- The last command removes the bad entry. (`polar` was never added.)

## Interview points
- "Live driver positions go in **Redis GEO**, not Postgres. The data changes every few seconds, only the latest value matters, and losing it on a restart is harmless because drivers resend."
- "GEO is a **sorted set** whose score is a geohash. Re-adding a driver overwrites their position, so each driver has exactly one entry, and `GEOSEARCH` can answer radius queries."
- "I validate at the edge: `@NotNull` on boxed `Double` so a missing field is rejected, plus range checks matching Redis's real limits (latitude ±85.05)."
- "`lastSeen` uses **server time** from an injected `Clock`. Phone clocks can't be trusted, and the Clock lets tests control time."
- "Position write and `lastSeen` write aren't atomic. I accept that because the failure leaves a driver without `lastSeen`, and a driver with no `lastSeen` counts as stale, so the failure is safe."

**Out-of-scope interview points** (not built):
- Keeping location history for replay and analytics: append to Kafka or a time-series database, separate from the live store.
- GPS accuracy and spoofing: low-accuracy or impossible jumps in position should be filtered or flagged.
- Client-side batching and adaptive frequency: send less often when stationary to save battery and server load.

**Likely follow-up:** "A million drivers send a location every 4 seconds. Will this design hold?"
**Short answer:** That is about 250,000 updates per second, or 500,000 Redis commands, which is too much for one Redis. I'd shard the geo data by city or region (one key per region, for example `drivers:geo:{city}`). I'd pipeline commands, and have the app send less often when the driver is stationary.

## Check questions (answer in your own words)
1. Why do we keep live driver positions in Redis and not in the Postgres `trip` table?
2. Redis `GEOADD` wants longitude first. What goes wrong if our code swaps the order, and why doesn't Redis warn us?

If you get stuck, send me what you think so far and I'll give you smaller hints, as I did last time.

## Do-not-forget
- `./mvnw test` still needs the compose Postgres running. Testcontainers for Postgres comes in checkpoint 4. Redis in the tests is separate from your compose Redis.
- Old drivers are never removed from `drivers:geo` or `drivers:lastSeen`. Checkpoint 3 *ignores* stale drivers, and a cleanup remains a loose end.
- Anyone can post for any `driverId`. Authentication is out of scope, but you can mention it in an interview.
- Too-frequent updates are not limited yet. That is checkpoint 8.
- Each test class starts its own Redis container, which is slower. Checkpoint 9 shares one container.
- Redis in compose has no volume, so `docker compose down` or a restart wipes positions. That is fine for live data.
- `Clock` is injected for the first time here. Checkpoint 3 adds a fixed clock for the stale tests.