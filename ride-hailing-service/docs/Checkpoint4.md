# Checkpoint 4: Trip request and matching

**What we're building:** `POST /trips` saves a trip, finds the nearest free driver, and claims that driver with one atomic Redis command, so two riders can never get the same driver.

## Recap
- `POST /drivers/{id}/location` writes position to `drivers:geo` and a server-time `lastSeen` to `drivers:lastSeen`.
- `DriverSearchService.findNearest` returns the nearest fresh, non-busy drivers, using `drivers:busy` (nothing writes to it yet).
- `Trip` (with `@Version`), `TripStatus` and the Flyway `trip` table exist, but nothing saves a trip yet.

## What we'll do
1. Add Testcontainers Postgres, so tests stop depending on your compose database.
2. Add `Trip.matchWith`, `TripRepository`, and two DTO records.
3. Add `DriverClaimService` (the atomic claim) and `TripService` (the matching flow).
4. Add `TripController` (`POST /trips`) and a 409 handler for lock conflicts.
5. Write the integration test, run it, then do the experiment.

## Design decisions

**Race 1: two trips want the same driver.**
- **Option A, `@Version` on trip:** this does not help. Two riders create two different trip rows, and each row has its own version, so Postgres never sees a conflict.
- **Option B, pessimistic lock (`SELECT ... FOR UPDATE`):** there is no driver row in Postgres to lock. Drivers live in Redis.
- **Option C, claim the driver in Redis with `SADD drivers:busy <id>`:** chosen. `SADD` returns 1 if it added the member and 0 if it was already there. Redis runs one command at a time, so exactly one caller gets the 1. This is the same idea as compare-and-swap.
- **Option D, check-then-set (`SISMEMBER`, then `SADD`):** this is the trap. Two requests can both see "free" before either writes.

**Race 2: one trip assigned twice.** Here `@Version` is the right tool. If two requests load trip v0 and both save, the second `UPDATE ... WHERE version = 0` matches 0 rows. Spring throws `ObjectOptimisticLockingFailureException`, and we map it to 409. In this checkpoint one request creates and matches the trip, so you can't trigger it yet. It starts to matter in checkpoint 5.

**No `@Transactional` around the whole flow.** One big transaction would hold a DB connection while we call Redis, and a rollback can't undo a Redis write. Each `repository.save()` is already its own small transaction, so we use those.

**Dual write.** We write to two systems with no shared transaction. The order is:
1. Save the trip as REQUESTED (Postgres).
2. Claim the driver (Redis).
3. Save the trip as MATCHED (Postgres).

If step 3 fails, we compensate by releasing the claim (`SREM`). If the whole process dies between steps 2 and 3, the driver stays busy forever. That is a known leak, and it is in Do-not-forget.

**No driver available.** The trip stays REQUESTED and we return 201. The alternative, a 409 with an orphan trip row, is worse. Nothing retries a REQUESTED trip yet.

**Scope.** I'm adding no `GET /trips/{id}`. You'll verify with `psql` and `redis-cli` instead.

## New concepts, in tiny examples

**1. Spring Data JPA repository.** You write an interface, and Spring generates the class.
```java
// Standalone example: a repository for a "Book" entity with a UUID id
public interface BookRepository extends JpaRepository<Book, UUID> {
}
// Spring now gives you save(book), findById(id), deleteAll() ... with no code.
// Each call runs in its own small transaction.
```
In our project it's `TripRepository extends JpaRepository<Trip, UUID>`. iOS comparison: like a Core Data or SwiftData context that you didn't have to write.

**2. `@Version`, which you already have on `Trip`.** Here is how it behaves at runtime:
```java
// Two requests load the same row (version = 3)
// Request A: UPDATE trip SET ..., version = 4 WHERE id = ? AND version = 3   -> 1 row, success
// Request B: UPDATE trip SET ..., version = 4 WHERE id = ? AND version = 3   -> 0 rows
//            Hibernate sees 0 rows and throws -> Spring wraps it as ObjectOptimisticLockingFailureException
```
It is like an HTTP `ETag` with `If-Match`: "update only if nobody changed it since I read it".

**3. `SADD` as an atomic claim.**
```java
// Standalone: only one thread/process can ever get 'true' for the same name
Long added = redis.opsForSet().add("claims", "driver-1"); // 1 = I added it, 0 = it was there
boolean iWon = added != null && added == 1;
```

**4. `@ExceptionHandler` for 409.** You already use this for the 400. This is the same pattern with a different exception type and status.

## Predict first (answer before you run anything)
1. One driver is nearby. Two riders call `POST /trips` at the same moment. Which of the two systems, Postgres or Redis, decides who gets the driver, and why doesn't `@Version` on `trip` decide it?
2. After the first successful `POST /trips`, what do you expect in the `trip` table (status, driver_id, version) and in `drivers:busy`?

Reply with your guesses and I'll confirm before you continue. I put the steps below so you can read ahead.

## Steps

### Step 1: Testcontainers Postgres
You approved this dependency in the map. Add it to `pom.xml` next to `testcontainers-junit-jupiter` (the version comes from Spring Boot):
```xml
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>testcontainers-postgresql</artifactId>
    <scope>test</scope>
</dependency>
```
Edit the test base class `AbstractRedisIntegrationTest`. Add the container and its import, and leave the Redis part as it is:
```java
import org.testcontainers.postgresql.PostgreSQLContainer;

    @Container
    @ServiceConnection // Spring Boot points the datasource (and Flyway) at this container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");
```
I'm not renaming the class, because that would touch four earlier test files. The rename is in Do-not-forget.

Make `RideHailingServiceApplicationTests` extend `AbstractRedisIntegrationTest` too. It extends nothing now, so it still needs your compose database. If the import doesn't resolve, send me the error. The package changed between Testcontainers versions.

### Step 2: Domain method, repository, DTOs
Add this method to `Trip.java`. It changes state inside the class, so nobody else sets fields directly:
```java
public void matchWith(String driverId, Instant now) {
    if (status != TripStatus.REQUESTED) {
        throw new IllegalStateException("Only a REQUESTED trip can be matched, but it is " + status);
    }
    this.driverId = driverId;
    this.status = TripStatus.MATCHED;
    this.updatedAt = now;
}
```
`repository/TripRepository.java`:
```java
package com.sunbreathingcode.ride_hailing_service.repository;

import com.sunbreathingcode.ride_hailing_service.model.Trip;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface TripRepository extends JpaRepository<Trip, UUID> {
}
```
`dto/CreateTripRequest.java`:
```java
package com.sunbreathingcode.ride_hailing_service.dto;

import jakarta.validation.constraints.*;

public record CreateTripRequest(@NotBlank String riderId,
                                @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double pickupLat,
                                @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double pickupLng) {
}
```
`dto/TripResponse.java`:
```java
package com.sunbreathingcode.ride_hailing_service.dto;

import com.sunbreathingcode.ride_hailing_service.model.Trip;
import com.sunbreathingcode.ride_hailing_service.model.TripStatus;
import java.util.UUID;

public record TripResponse(UUID id, String riderId, String driverId, TripStatus status) {
    // We never return the JPA entity itself. The DTO is the public contract.
    public static TripResponse from(Trip trip) {
        return new TripResponse(trip.getId(), trip.getRiderId(), trip.getDriverId(), trip.getStatus());
    }
}
```

### Step 3: The claim and the matching flow
`service/DriverClaimService.java`:
```java
package com.sunbreathingcode.ride_hailing_service.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import static com.sunbreathingcode.ride_hailing_service.service.DriverSearchService.BUSY_KEY;

@Service
@RequiredArgsConstructor
public class DriverClaimService {

    private final StringRedisTemplate redis;

    // true only for the ONE caller that added the driver to the busy set
    public boolean tryClaim(String driverId) {
        Long added = redis.opsForSet().add(BUSY_KEY, driverId);
        return added != null && added == 1;
    }

    // Checkpoint 5 also calls this when a trip completes or is cancelled
    public void release(String driverId) {
        redis.opsForSet().remove(BUSY_KEY, driverId);
    }
}
```
`service/TripService.java`:
```java
package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import com.sunbreathingcode.ride_hailing_service.model.Trip;
import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;

@Service
@RequiredArgsConstructor
public class TripService {

    private static final double SEARCH_RADIUS_KM = 5;
    private static final int CANDIDATES = 5;

    private final TripRepository tripRepository;
    private final DriverSearchService driverSearchService;
    private final DriverClaimService driverClaimService;
    private final Clock clock;

    // Deliberately NOT @Transactional: see "Design decisions".
    public Trip requestTrip(String riderId, double pickupLat, double pickupLng) {
        // 1. Save first. Even if no driver is found, the rider's request exists.
        Trip trip = tripRepository.save(new Trip(riderId, pickupLat, pickupLng, clock.instant()));

        // 2. Try the nearest drivers in order. The first successful claim wins.
        String driverId = claimNearestDriver(pickupLat, pickupLng);
        if (driverId == null) {
            return trip; // stays REQUESTED
        }

        // 3. Second write. If it fails, undo the Redis claim so the driver is not stuck busy.
        trip.matchWith(driverId, clock.instant());
        try {
            return tripRepository.save(trip);
        } catch (RuntimeException e) {
            driverClaimService.release(driverId); // compensation
            throw e;
        }
    }

    private String claimNearestDriver(double lat, double lng) {
        // findNearest already skips stale and busy drivers. Another request may claim one of
        // them right after the search, so tryClaim is the real decision, not the search.
        for (NearbyDriverResponse candidate : driverSearchService.findNearest(lat, lng, SEARCH_RADIUS_KM, CANDIDATES)) {
            if (driverClaimService.tryClaim(candidate.driverId())) {
                return candidate.driverId();
            }
        }
        return null;
    }
}
```

### Step 4: Controller and the 409 handler
`controller/TripController.java`:
```java
package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.dto.CreateTripRequest;
import com.sunbreathingcode.ride_hailing_service.dto.TripResponse;
import com.sunbreathingcode.ride_hailing_service.service.TripService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trips")
@RequiredArgsConstructor
public class TripController {

    private final TripService tripService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TripResponse create(@Valid @RequestBody CreateTripRequest request) {
        return TripResponse.from(tripService.requestTrip(request.riderId(), request.pickupLat(), request.pickupLng()));
    }
}
```
Add this method to `ApiExceptionHandler`, with the import `org.springframework.orm.ObjectOptimisticLockingFailureException`:
```java
@ExceptionHandler(ObjectOptimisticLockingFailureException.class)
public ProblemDetail handleLockConflict(ObjectOptimisticLockingFailureException ex) {
    // Someone else changed this row first. The client should reload and retry.
    return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The trip was changed by another request. Reload and retry.");
}
```
We can't trigger this handler yet. It gets its first real test in checkpoint 5.

### Step 5: Test, then run
`controller/TripControllerTest.java`. The imports match your `DriverLocationControllerTest`:
```java
package com.sunbreathingcode.ride_hailing_service.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@AutoConfigureMockMvc
class TripControllerTest extends AbstractRedisIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private StringRedisTemplate redis;
    @Autowired private TripRepository tripRepository;

    @BeforeEach
    void cleanBothStores() {
        // Containers are shared by all tests in the class, so start each test empty.
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        tripRepository.deleteAll();
    }

    private void driverAt(String driverId, double lat, double lng) throws Exception {
        mockMvc.perform(post("/drivers/" + driverId + "/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":" + lat + ",\"lng\":" + lng + "}")).andExpect(status().isNoContent());
    }

    // The rider is always at 12.9716, 77.5946
    private ResultActions requestTrip(String riderId) throws Exception {
        return mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"" + riderId + "\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}"));
    }

    @Test
    void noDriverNearbyLeavesTripRequested() throws Exception {
        requestTrip("rider-1").andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("REQUESTED"));
    }

    @Test
    void nearestDriverIsMatched() throws Exception {
        driverAt("driver-far", 12.9900, 77.6100);  // about 2.5 km away
        driverAt("driver-near", 12.9720, 77.5950); // about 60 m away

        requestTrip("rider-1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("MATCHED"))
                .andExpect(jsonPath("$.driverId").value("driver-near"));
    }

    @Test
    void sameDriverIsNeverGivenToTwoTrips() throws Exception {
        driverAt("driver-1", 12.9720, 77.5950);

        requestTrip("rider-1").andExpect(jsonPath("$.status").value("MATCHED"));
        requestTrip("rider-2").andExpect(jsonPath("$.status").value("REQUESTED"));
    }
}
```
Run it (Docker Desktop must be on):
```
./mvnw test -Dtest=TripControllerTest
./mvnw test
```
For the experiment, start the compose containers and the app:
```
docker compose up -d
./mvnw spring-boot:run
```

## Verify

| Check                                                                                                                        | Expected result                                                                       |
| ---------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| `./mvnw test -Dtest=TripControllerTest`                                                                                      | 3 tests pass, and the log shows a Postgres container starting and Flyway running `V1` |
| `./mvnw test` (compose containers stopped)                                                                                   | all tests pass, so tests no longer need compose                                       |
| `POST /trips` with a body missing `riderId`                                                                                  | 400                                                                                   |
| Register `d1` at 12.9716, 77.5946, then `POST /trips`                                                                        | 201, `status: MATCHED`, `driverId: d1`                                                |
| `docker compose exec postgres psql -U ridehailing -d ridehailing -c "select rider_id, driver_id, status, version from trip"` | one row, MATCHED, `d1`, version 1 (insert is 0, the match update makes it 1)          |
| `docker compose exec redis redis-cli SMEMBERS drivers:busy`                                                                  | `d1`                                                                                  |
| `GET /drivers/nearby?lat=12.9716&lng=77.5946`                                                                                | `d1` is no longer in the result (needs the `@DecimalMin` fix for `lng`)               |

Use your own service names from `docker-compose.yml` if they differ from `postgres` and `redis`.

## Experiment (2 minutes)
Register one driver, then fire five trip requests at once:
```
curl -s -X POST localhost:8080/drivers/d1/location -H 'Content-Type: application/json' -d '{"lat":12.9716,"lng":77.5946}'
for i in 1 2 3 4 5; do
  curl -s -X POST localhost:8080/trips -H 'Content-Type: application/json' \
    -d "{\"riderId\":\"rider-$i\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}" & done; wait
```
Look for two things:
- **The limit.** Exactly one response is MATCHED, and four are REQUESTED. In Postgres those four rows stay REQUESTED forever, because nothing retries them. A rider whose request fails to match is stuck.
- **The trap.** Imagine `tryClaim` was `if (!isMember) add(...)`. Under this same burst, two requests could both pass the check, and both would return MATCHED with `d1`. The single `SADD` is what makes this safe. Say "atomic" out loud in the interview.

## Interview points
- "Two riders, one driver, is a race between two different trip rows. `@Version` on the trip can't see it. I claim the driver with `SADD`, which Redis runs atomically, so exactly one request gets 1 back."
- "`@Version` protects one row from lost updates. I use it for 'the same trip changed twice', and a conflict becomes 409."
- "Postgres and Redis can't share a transaction, so this is a dual write. I order the steps so the failure is recoverable. The trip is saved first, then the claim, then the match update, and if the last step fails I release the claim."
- "I don't wrap the Redis call in `@Transactional`. It would hold a DB connection during network I/O, and a rollback can't undo Redis."
- "The search is advisory and the claim is the decision. The search can return a driver that another request takes a millisecond later, so I loop through the candidates."

**Likely follow-up:** "What if the app crashes after the claim but before the trip is updated?"
**Short answer:** The driver stays busy with no trip. A claim with an expiry (`SET key NX PX 30000` per driver) or a periodic reconciliation job that compares `drivers:busy` against active trips would fix it. I'd build that before production.

**Out-of-scope interview points (not built):**
- Batch matching vs greedy nearest: real systems collect requests for a few seconds and solve an assignment problem, which gives better total wait time than first-come nearest.
- Driver accept/decline: the offer goes to one driver with a timeout, then to the next. Our model assigns instantly.
- Surge pricing: it is demand-versus-supply per area, computed from the same geo data, and has nothing to do with the matching race.

## Check questions (answer in your own words)
1. Why would `@Version` on `Trip` not stop two riders from getting the same driver, and what does stop it?
2. A friend suggests wrapping `requestTrip` in one `@Transactional` so it is "all or nothing". Name two problems with that here.

I won't give the answers until you reply.

## Do-not-forget
- **Stuck-busy driver:** a crash between claim and match leaves the driver in `drivers:busy` forever. Checkpoint 5 releases the driver on COMPLETED or CANCELLED, but the crash leak stays unsolved. It goes in the README under "what I'd change".
- **Unmatched trips:** they stay REQUESTED with no retry. Checkpoint 5 lets the rider cancel them.
- **`matchWith` is temporary:** its one status check gets replaced by the transition map in checkpoint 5.
- **The 409 handler is untested** until checkpoint 5 or 9 causes a real version conflict.
- **Rename `AbstractRedisIntegrationTest`** to `AbstractIntegrationTest` in checkpoint 9. It now starts Postgres too.
- **Open items from before:** your checkpoint 2 prediction and the check questions from checkpoints 2 and 3. Any `SADD` you did by hand in checkpoint 3 is still in `drivers:busy`, so `DEL drivers:busy` before the experiment.