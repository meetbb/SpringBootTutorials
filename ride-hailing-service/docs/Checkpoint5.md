# Checkpoint 5: Trip state machine and idempotency

**What we're building:** four endpoints (`arrive`, `start`, `complete`, `cancel`) that move a trip along its life cycle, reject invalid moves with 409, are safe to retry, and free the driver when the trip ends.

I only read your files. Nothing has been edited. I can see the `lng` fix in `DriverSearchController`, so that bug is closed.

## Recap
- `POST /trips` saves a REQUESTED trip, claims the nearest free driver with `SADD`, and saves it as MATCHED.
- `drivers:busy` holds claimed drivers, but nothing removes a driver yet.
- `Trip.matchWith` has one temporary status check, and the 409 handler for optimistic locking exists but has never fired.

## What we'll do
1. Put the allowed moves into `TripStatus`, and add two exceptions with 409 and 404 handlers.
2. Add `Trip.transitionTo`, and rebuild `matchWith` on top of it.
3. Add `TripService.transition`, which handles retries and frees the driver.
4. Add the four endpoints to `TripController`.
5. Write the lifecycle tests and run them.

## Design decisions

**Where the rules live: inside `TripStatus`, as a `switch` expression.**
- **Option A, a `Map<TripStatus, Set<TripStatus>>`:** this works, but nothing forces you to add an entry when a new status appears.
- **Option B, Spring State Machine:** this is a whole framework for six states and nine arrows.
- **Option C, an enum with a `switch` expression:** chosen. Without a `default`, the compiler refuses to build if a status is not handled. I'm changing the map idea from the plan to this, because the compiler checks it for us.

| From                 | Allowed next              |
| -------------------- | ------------------------- |
| REQUESTED            | MATCHED, CANCELLED        |
| MATCHED              | DRIVER_ARRIVED, CANCELLED |
| DRIVER_ARRIVED       | IN_PROGRESS, CANCELLED    |
| IN_PROGRESS          | COMPLETED                 |
| COMPLETED, CANCELLED | nothing (terminal)        |

Cancelling during the ride is not allowed in this model. The rules for a mid-ride cancel (partial fare, safety stop) are product decisions, so they're an interview bullet and not code.

**Who enforces the rules: the `Trip` entity.** A service that sets `trip.status = X` can skip the check. `trip.transitionTo(X)` can't be bypassed, because there is no public setter.

**Idempotency (a retry gives the same result as the first call).**
- **Option A, `Idempotency-Key` header:** the client sends a unique key, and the server stores key to response. It is the right tool for `POST /trips`, where a retry would create a second trip. It needs a storage table and expiry, so it's an interview point only.
- **Option B, natural idempotency:** chosen. These endpoints say "make the trip DRIVER_ARRIVED". If it already is, return 200 and change nothing. The target state is the key.

**Order when freeing the driver: save the trip first, release the driver second.**
- Release first, then a failed save: the driver is free while the trip is still active, so someone else can take them (double assignment).
- Save first, then a failed release: the driver stays busy with no active trip, which is the known leak from checkpoint 4. This one wastes capacity but never double-books anyone.

We pick the failure that wastes instead of the one that corrupts.

**Concurrency:** two requests load the same trip at `version 3`, and one saves first. The loser's `UPDATE ... WHERE version = 3` matches 0 rows, and Spring throws `ObjectOptimisticLockingFailureException`. This is the first time your 409 handler from checkpoint 4 actually fires.

**Trade-off:** natural idempotency means a retry after a lost response gets a 200 with the current state. The client can't tell whether it was its own call or another caller's that moved the trip. For this API that's fine.

## New concepts, in tiny examples

**1. An enum with behaviour and an exhaustive `switch` expression.**
```java
// Standalone: a traffic light that knows its own next colour
enum Light {
    RED, GREEN, YELLOW;

    Light next() {
        return switch (this) {      // no 'default': add a new colour and this line won't compile
            case RED -> GREEN;
            case GREEN -> YELLOW;
            case YELLOW -> RED;
        };
    }
}
// Light.RED.next() == GREEN
```
In our project it's `canMoveTo(target)`, which returns true or false for each status.

**2. Idempotent vs not idempotent.**
```java
// Standalone
list.add("x");        // NOT idempotent: calling it twice gives two items
set.add("x");         // idempotent in effect: twice still gives one item
status = ARRIVED;     // idempotent: setting it twice leaves the same state
counter++;            // NOT idempotent
```
"Move to DRIVER_ARRIVED" is the third kind. Retrying a lost response is safe.

**3. Custom exception mapped to a status.** You already map exceptions in `@RestControllerAdvice`. We add two more: `InvalidTripTransitionException` maps to 409, and `TripNotFoundException` maps to 404. Same pattern, nothing new to learn.

## Predict first (answer before you run anything)
1. The rider taps cancel on a MATCHED trip while the driver taps arrive, within the same millisecond. Both requests loaded the trip at the same version. What does each caller get back, and what is in the database afterwards?
2. A phone sends `complete`, the server finishes it, and the reply is lost. The app retries. What should the retry return, and why?
3. When cancelling, should we release the driver in Redis before or after saving the trip, and why?

Reply with your guesses and I'll check them before you continue. The steps are below so you can read ahead.

## Steps

### Step 1: Rules and exceptions
Replace `model/TripStatus.java`:
```java
package com.sunbreathingcode.ride_hailing_service.model;

public enum TripStatus {
    REQUESTED, MATCHED, DRIVER_ARRIVED, IN_PROGRESS, COMPLETED, CANCELLED;

    // The whole state machine in one place. No 'default' on purpose:
    // if you add a new status, the compiler forces you to decide its moves.
    public boolean canMoveTo(TripStatus target) {
        return switch (this) {
            case REQUESTED -> target == MATCHED || target == CANCELLED;
            case MATCHED -> target == DRIVER_ARRIVED || target == CANCELLED;
            case DRIVER_ARRIVED -> target == IN_PROGRESS || target == CANCELLED;
            case IN_PROGRESS -> target == COMPLETED;
            case COMPLETED, CANCELLED -> false; // terminal: nothing leaves these states
        };
    }
}
```
`exception/InvalidTripTransitionException.java`:
```java
package com.sunbreathingcode.ride_hailing_service.exception;

import com.sunbreathingcode.ride_hailing_service.model.TripStatus;

public class InvalidTripTransitionException extends RuntimeException {
    public InvalidTripTransitionException(TripStatus from, TripStatus to) {
        super("Cannot move a trip from " + from + " to " + to);
    }
}
```
`exception/TripNotFoundException.java`:
```java
package com.sunbreathingcode.ride_hailing_service.exception;

import java.util.UUID;

public class TripNotFoundException extends RuntimeException {
    public TripNotFoundException(UUID id) {
        super("Trip " + id + " not found");
    }
}
```
Add these two methods to `ApiExceptionHandler`:
```java
@ExceptionHandler(InvalidTripTransitionException.class)
public ProblemDetail handleInvalidTransition(InvalidTripTransitionException ex) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
}

@ExceptionHandler(TripNotFoundException.class)
public ProblemDetail handleTripNotFound(TripNotFoundException ex) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
}
```

### Step 2: `Trip` enforces the rules
In `Trip.java`, replace `matchWith` and add `transitionTo`. Add the import `com.sunbreathingcode.ride_hailing_service.exception.InvalidTripTransitionException`.
```java
// The only way to change status. There is no public setter, so the rules cannot be skipped.
public void transitionTo(TripStatus target, Instant now) {
    if (!status.canMoveTo(target)) {
        throw new InvalidTripTransitionException(status, target);
    }
    this.status = target;
    this.updatedAt = now;
}

public void matchWith(String driverId, Instant now) {
    transitionTo(TripStatus.MATCHED, now); // checks that we are REQUESTED, then sets MATCHED
    this.driverId = driverId;
}
```
The checkpoint 4 flow is unchanged. `matchWith` now throws `InvalidTripTransitionException` instead of `IllegalStateException`.

### Step 3: `TripService.transition`
Add this method to `TripService`. Add the imports `TripNotFoundException`, `TripStatus` and `java.util.UUID`.
```java
// Deliberately not @Transactional, for the same reasons as requestTrip.
public Trip transition(UUID tripId, TripStatus target) {
    Trip trip = tripRepository.findById(tripId).orElseThrow(() -> new TripNotFoundException(tripId));

    // Retry of a call that already worked: same answer, no change, no version bump.
    if (trip.getStatus() == target) {
        return trip;
    }

    trip.transitionTo(target, clock.instant()); // throws -> 409 if the move is not allowed
    Trip saved = tripRepository.save(trip);     // version check: a concurrent change throws -> 409

    // Save first, release second: if release fails we waste a driver, we never double-book one.
    boolean tripEnded = target == TripStatus.COMPLETED || target == TripStatus.CANCELLED;
    if (tripEnded && saved.getDriverId() != null) {
        driverClaimService.release(saved.getDriverId());
    }
    return saved;
}
```
Note that the retry path returns before any release. That is deliberate (see the experiment).

### Step 4: Four endpoints
Add these to `TripController`. Add the imports `java.util.UUID` and `TripStatus`.
```java
@PostMapping("/{id}/arrive")
public TripResponse arrive(@PathVariable UUID id) {
    return TripResponse.from(tripService.transition(id, TripStatus.DRIVER_ARRIVED));
}

@PostMapping("/{id}/start")
public TripResponse start(@PathVariable UUID id) {
    return TripResponse.from(tripService.transition(id, TripStatus.IN_PROGRESS));
}

@PostMapping("/{id}/complete")
public TripResponse complete(@PathVariable UUID id) {
    return TripResponse.from(tripService.transition(id, TripStatus.COMPLETED));
}

@PostMapping("/{id}/cancel")
public TripResponse cancel(@PathVariable UUID id) {
    return TripResponse.from(tripService.transition(id, TripStatus.CANCELLED));
}
```
They return 200 with the trip. These are actions, not new resources, so there is no 201 here.

### Step 5: Tests
`controller/TripTransitionTest.java`. It uses the same base class and clean-up as `TripControllerTest`.
```java
package com.sunbreathingcode.ride_hailing_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import com.sunbreathingcode.ride_hailing_service.service.DriverSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

@AutoConfigureMockMvc
class TripTransitionTest extends AbstractRedisIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private StringRedisTemplate redis;
    @Autowired private TripRepository tripRepository;

    @BeforeEach
    void cleanBothStores() {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        tripRepository.deleteAll();
    }

    // Creates one driver and one MATCHED trip, and returns the trip id.
    private UUID matchedTrip() throws Exception {
        mockMvc.perform(post("/drivers/driver-1/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":12.9720,\"lng\":77.5950}")).andExpect(status().isNoContent());
        mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"rider-1\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}"))
                .andExpect(jsonPath("$.status").value("MATCHED"));
        return tripRepository.findAll().get(0).getId();
    }

    private ResultActions act(UUID id, String action) throws Exception {
        return mockMvc.perform(post("/trips/" + id + "/" + action));
    }

    private boolean isBusy(String driverId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(DriverSearchService.BUSY_KEY, driverId));
    }

    @Test
    void fullLifecycleFreesTheDriverAtTheEnd() throws Exception {
        UUID id = matchedTrip();
        act(id, "arrive").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRIVER_ARRIVED"));
        act(id, "start").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        assertThat(isBusy("driver-1")).isTrue(); // still busy during the ride
        act(id, "complete").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
        assertThat(isBusy("driver-1")).isFalse();
    }

    @Test
    void skippingAStepReturns409() throws Exception {
        UUID id = matchedTrip();
        act(id, "complete").andExpect(status().isConflict()); // MATCHED -> COMPLETED is not allowed
    }

    @Test
    void retryingTheSameActionIsSafe() throws Exception {
        UUID id = matchedTrip();
        act(id, "arrive").andExpect(status().isOk());
        act(id, "arrive").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRIVER_ARRIVED"));
    }

    @Test
    void cancelFreesTheDriver() throws Exception {
        UUID id = matchedTrip();
        act(id, "cancel").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(isBusy("driver-1")).isFalse();
    }

    @Test
    void cannotCancelACompletedTrip() throws Exception {
        UUID id = matchedTrip();
        act(id, "arrive");
        act(id, "start");
        act(id, "complete");
        act(id, "cancel").andExpect(status().isConflict());
    }

    @Test
    void unknownTripReturns404() throws Exception {
        act(UUID.randomUUID(), "arrive").andExpect(status().isNotFound());
    }
}
```
Run:
```
./mvnw test -Dtest=TripTransitionTest
./mvnw test
```

## Verify

| Check                                                              | Expected result                                                   |
| ------------------------------------------------------------------ | ----------------------------------------------------------------- |
| `./mvnw test -Dtest=TripTransitionTest`                            | 6 tests pass                                                      |
| `./mvnw test`                                                      | all earlier tests still pass (`TripControllerTest` too)           |
| `POST /trips/{id}/arrive` on a MATCHED trip                        | 200, `status: DRIVER_ARRIVED`                                     |
| Same `arrive` again                                                | 200, same body                                                    |
| `POST /trips/{id}/complete` on a MATCHED trip                      | 409 with a message `Cannot move a trip from MATCHED to COMPLETED` |
| `POST /trips/{random-uuid}/arrive`                                 | 404                                                               |
| `redis-cli SMEMBERS drivers:busy` after complete or cancel         | the driver is gone                                                |
| `select status, version from trip` after `arrive`, retry, `arrive` | version goes up once, not twice                                   |

## Experiment (2 minutes): the retry that must not release
Clean start, then:
```
redis-cli FLUSHALL
# One driver, trip A gets him
curl -s -X POST localhost:8080/drivers/d1/location -H 'Content-Type: application/json' -d '{"lat":12.9716,"lng":77.5946}'
curl -s -X POST localhost:8080/trips -H 'Content-Type: application/json' -d '{"riderId":"rider-A","pickupLat":12.9716,"pickupLng":77.5946}'
# Cancel A (use the id from psql: select id, rider_id from trip), so d1 is free again
curl -s -X POST localhost:8080/trips/<A-id>/cancel
# Trip B takes d1
curl -s -X POST localhost:8080/trips -H 'Content-Type: application/json' -d '{"riderId":"rider-B","pickupLat":12.9716,"pickupLng":77.5946}'
# Retry the cancel of A (the "lost reply" case)
curl -s -X POST localhost:8080/trips/<A-id>/cancel
redis-cli SMEMBERS drivers:busy
```
Expected: `d1` is **still** in `drivers:busy`, and B still has him. The retry returned 200 and released nothing.

**The trap:** if `transition` released the driver on every cancel, the retry would free **B's** driver, and a third rider could claim `d1` while B is on a trip. That is a double assignment created by a harmless-looking retry. Release only when a trip actually moves into a terminal state.

**The limit:** the cost is that if the server crashes after the save and before the release, the driver stays busy and the retry can't repair it. That's the known leak. A real fix needs a per-driver claim with an expiry, or a reconciliation job.

## Interview points
- "The state machine is an enum with a `switch` expression, and the entity owns the transition. There is no public status setter, so no service can skip the rules. Invalid moves return 409. The compiler also forces me to handle every new state."
- "I make the endpoints idempotent through the target state. 'Move to ARRIVED' on a trip that is already ARRIVED returns 200 and changes nothing, so retries after a lost response are safe. For `POST /trips` I'd use an `Idempotency-Key` header, because there is no target state to compare."
- "Concurrent transitions are caught by `@Version`. The second writer's `UPDATE ... WHERE version = n` hits 0 rows, and I return 409. The client reloads and sees the real state."
- "I save the trip first and release the driver second. If the release fails I waste a driver, but I never hand out one who is still on a trip. Retries don't release, otherwise a retry could free a driver who has since been given to another trip."
- "Postgres is the source of truth for trip state, and Redis `drivers:busy` is a derived claim. When they disagree after a crash, I trust Postgres and reconcile Redis."

**Likely follow-up:** "How do you make `POST /trips` safe to retry?"
**Short answer:** The client sends a unique `Idempotency-Key` header. The server stores the key with the response in a table with a unique constraint and an expiry. On a retry with the same key, it returns the stored response and creates no second trip. Without it, a lost reply plus a retry creates two trips and may claim two drivers.

**Out-of-scope interview points (not built):**
- Cancellation fees and rules: the fee depends on who cancels and when. Real systems compute it from the state and a timestamp, which is business logic outside the state machine.
- Event sourcing for trip history: store each transition as an event instead of overwriting the status, so you can replay and audit. It costs more storage and complexity.
- Saga pattern across services: if payment, matching and trips are separate services, a trip completes through a chain of steps with compensating actions on failure. It is our "release the claim if the save fails" idea at larger scale.

## Check questions (answer in your own words)
1. Why does a retried `complete` return 200, and why does that retry deliberately not release the driver in Redis?
2. Name the failure each ordering would cause: "release the driver, then save the trip" vs "save the trip, then release the driver". Which one do we accept, and why?

I won't give the answers until you reply.

## Do-not-forget
- **Crash between save and release** leaves the driver busy. This is still unsolved and goes in the README under "what I'd change at 100× traffic".
- **Trips stuck in REQUESTED** with no driver can only leave by `cancel`. Nothing retries matching.
- **A driver who goes stale mid-trip** stays on the trip, because stale only affects matching. That's fine, but be ready to say so.
- **Cancel from IN_PROGRESS is rejected.** That's a product decision, not a technical one.
- **`Idempotency-Key` is not built.** It's an interview point only.
- **Checkpoint 6** adds live updates. Its trigger will be the location endpoint looking up the driver's active trip, so we'll need a "find the active trip by driver" query then.
- **From earlier checkpoints:** rename `AbstractRedisIntegrationTest` in checkpoint 9, and decide about the `/drivers/nearby` debug endpoint.