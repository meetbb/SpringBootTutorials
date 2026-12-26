# Checkpoint 8: Rate limiting driver updates

**What we're building:** a per-driver speed limit on `POST /drivers/{id}/location`, so a buggy or hostile client can't flood Redis and every watching rider with updates. Updates that come too fast get `429 Too Many Requests`.

**Two things before the checkpoint:**

1. **I split the old "Protecting the system" checkpoint in two.** With WebSocket gone we have a free slot, and one checkpoint holding both rate limiting and a slow-consumer rewrite of the SSE registry would run well past your 60 minutes. The new plan is:
   - **Checkpoint 8 (this one):** rate limiting.
   - **Checkpoint 9:** slow SSE consumers ("latest wins"), plus the UDP explanation.
   - **Checkpoint 10:** integration tests.

   Together that's still 9 built checkpoints. Say so if you'd rather keep it as one.
2. **Checkpoint 7 is closed as explanation-only.** I checked your code. There is no websocket dependency and no STOMP class, so nothing needs undoing. `DriverLocationService` calls only `tripStreams.pushLocation`, as it should.

I only read your files. Nothing has been edited.

## Recap
- Driver updates go to Redis GEO and `lastSeen`. They are pushed to the rider over SSE (`TripStreamRegistry`, keyed by driver).
- Trips follow a state machine with 409 on invalid moves, retries are safe, and drivers are freed in Redis when a trip ends.
- `POST /drivers/{id}/location` accepts any number of updates per second from anyone, and every accepted one costs two Redis writes and one SSE push.

## What we'll do
1. Add a `RateLimitExceededException` and a handler that returns 429 with a `Retry-After` header.
2. Add `DriverUpdateRateLimiter`, built on one Redis command.
3. Call it first in `DriverLocationService.updateLocation`.
4. Switch the limit off for your existing tests, and write `DriverRateLimitTest`.
5. Run the tests, then the `curl` experiment.

## Design decisions

**What are we protecting?** Each accepted update costs 2 Redis writes plus a push to the rider. A phone with a bug (a loop sending every 20 ms) or a malicious script turns that into thousands of writes per second per driver. The server decides how fast it will listen.

**Which algorithm?**

| Algorithm                     | How it works                                                                                                | Weakness                                                                         |
| ----------------------------- | ----------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------- |
| **Fixed window**              | Count requests per clock window (`INCR` + `EXPIRE`), reject above N                                         | A burst at the window edge: 5 at 0:59 and 5 more at 1:00 means 10 in two seconds |
| **Sliding window**            | Keep timestamps of recent requests (a sorted set), count the last N seconds                                 | Accurate but uses memory per driver                                              |
| **Token bucket**              | A bucket refills at a steady rate, each request takes a token, and bursts are allowed up to the bucket size | Needs an atomic read-modify-write (usually a Lua script)                         |
| **Minimum interval (chosen)** | At most 1 update per interval, enforced by one key that expires on its own                                  | No bursts at all                                                                 |

Our choice is a token bucket of size 1. Location is "latest wins", so a rejected update loses almost nothing, because the next one is a second away. A phone that comes back online and flushes 5 queued positions gets 1 accepted and 4 rejected, which is fine.

**Where does the counter live: Redis or in the instance's memory?**
- **In memory:** zero network cost. But with 3 instances behind a balancer, one driver's requests are spread across all of them, so the driver gets about 3× the intended limit. It's the same private-state problem as Part 3 of your checkpoint 7 notes.
- **Redis (chosen):** one shared answer, at the price of one extra Redis round trip per update.

**Per driver, not per IP.** Many drivers share one carrier IP, so an IP limit would punish them together. The catch is that the driver id comes from the URL, which is unauthenticated. Anyone could spam `POST /drivers/d1/location` and use up `d1`'s allowance, which would block the real driver. Auth is out of scope, so say it in the interview.

**429 or silent drop?** A silent `204` hides the problem from the client developer. `429` plus `Retry-After` tells a buggy client what is wrong and when to retry.

**Where in the code?** The rule is about drivers, so it lives in the service layer. A general rule ("100 requests per minute per user") would be a `HandlerInterceptor`, which is like the `ChannelInterceptor` from your notes but for HTTP.

**Redis' clock, not ours.** The key expires on Redis's clock, so `MutableClock` can't move it. One test needs a real short wait. That's the one place we accept `Thread.sleep`.

**If Redis is down:** the limiter fails, and so would the GEO write right after it. There's no fail-open question here because ingestion can't work without Redis anyway.

## New concepts, in tiny examples

**1. `SET key value NX PX ms`.** Try it in `redis-cli`:
```
> SET gate:d1 1 NX PX 1000     # NX = only if the key does NOT exist, PX = delete it after 1000 ms
OK                              # first caller wins
> SET gate:d1 1 NX PX 1000
(nil)                           # key exists: rejected
> PTTL gate:d1
(integer) 640                   # milliseconds left; -2 means the key is already gone
```
The check and the write are one command, so two simultaneous requests can't both pass. It's the same lesson as `SADD` in checkpoint 4.

**2. A property with a default, in a hand-written constructor.**
```java
// Standalone
@Component
class Greeter {
    private final int times;
    Greeter(@Value("${app.greeter.times:3}") int times) {   // 3 is used if the property is missing
        this.times = times;
    }
}
```
We use an explicit constructor because Lombok's `@RequiredArgsConstructor` doesn't copy `@Value` onto the constructor parameter.

**3. 429 with a header.**
```java
return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)   // 429
        .header(HttpHeaders.RETRY_AFTER, "1")                // "try again in 1 second"
        .body(problemDetail);
```
**iOS comparison:** Combine's `.throttle(for: .seconds(3), scheduler: DispatchQueue.main, latest: true)` does the same thing on the client. `latest: true` means "keep the newest value". Well-behaved clients limit themselves, and the server limit is for the ones that don't. `CLLocationManager.distanceFilter` is the other client-side control.

## Predict first (answer before you run anything)
1. A driver app has a bug and sends an update every 200 ms. What should the server do with updates 2 to 5 in each second: reject them or queue them for later? Why is dropping them safe here?
2. In `SET key 1 NX PX 1000`, what do you think `NX` and `PX` do? Why must this be one command and not "check, then set"?
3. The limiter lived in each instance's memory, with 3 instances behind a round-robin balancer. How many updates per second could one driver actually get through, if the limit were 1 per second?

Reply with your guesses and I'll check them before you continue. The steps are below so you can read ahead.

## Steps

### Step 1: Exception and 429 handler
`exception/RateLimitExceededException.java`:
```java
package com.sunbreathingcode.ride_hailing_service.exception;

public class RateLimitExceededException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitExceededException(String driverId, long retryAfterSeconds) {
        super("Too many location updates from driver " + driverId);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
```
Add to `ApiExceptionHandler` (imports `ResponseEntity` and `HttpHeaders`):
```java
@ExceptionHandler(RateLimitExceededException.class)
public ResponseEntity<ProblemDetail> handleRateLimit(RateLimitExceededException ex) {
    ProblemDetail body = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, ex.getMessage());
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds())) // seconds, as a string
            .body(body);
}
```

### Step 2: The limiter
`service/DriverUpdateRateLimiter.java`:
```java
package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.exception.RateLimitExceededException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class DriverUpdateRateLimiter {

    private static final String KEY_PREFIX = "drivers:ratelimit:";

    private final StringRedisTemplate redis;
    private final Duration minInterval;

    // Explicit constructor: @Value must sit on the constructor parameter.
    // Default 1000 ms = one accepted update per driver per second.
    public DriverUpdateRateLimiter(StringRedisTemplate redis,
                                   @Value("${app.location.min-interval-ms:1000}") long minIntervalMs) {
        this.redis = redis;
        this.minInterval = Duration.ofMillis(minIntervalMs);
    }

    // Throws if this driver sent an update less than 'minInterval' ago.
    public void checkAllowed(String driverId) {
        if (minInterval.compareTo(Duration.ZERO) <= 0) {
            return; // 0 or less switches the limit off (our tests use this)
        }
        // SET key 1 NX PX <ms>: succeeds only if the key does not exist, and the key deletes itself
        // after minInterval. One command, so two simultaneous requests cannot both pass.
        Boolean accepted = redis.opsForValue().setIfAbsent(KEY_PREFIX + driverId, "1", minInterval);
        if (!Boolean.TRUE.equals(accepted)) {
            long retryAfterSeconds = Math.max(1, (minInterval.toMillis() + 999) / 1000); // round up to whole seconds
            throw new RateLimitExceededException(driverId, retryAfterSeconds);
        }
    }
}
```

### Step 3: Check first, then write
In `DriverLocationService`, add a field next to the others and one line at the top of the method. Lombok adds it to the constructor.
```java
private final DriverUpdateRateLimiter rateLimiter;

public void updateLocation(String driverId, double lat, double lng) {
    rateLimiter.checkAllowed(driverId); // throws -> 429, BEFORE any Redis write or push
    // Point(x, y): x is LONGITUDE, y is LATITUDE. Redis wants longitude first.
    redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), driverId);
    redis.opsForHash().put(LAST_SEEN_KEY, driverId, String.valueOf(clock.millis()));
    tripStreams.pushLocation(driverId, lat, lng);
}
```
A rejected update doesn't refresh `lastSeen`. That is fine, because the previous accepted update was less than one interval ago.

### Step 4: Tests
**Switch the limit off for existing tests.** Several of them (`TripStreamTest`, the search tests) send two updates for the same driver within a second. In `AbstractRedisIntegrationTest`, add the annotation and import:
```java
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@TestPropertySource(properties = "app.location.min-interval-ms=0") // limit off by default in tests
@Testcontainers
public abstract class AbstractRedisIntegrationTest {
```
`controller/DriverRateLimitTest.java`:
```java
package com.sunbreathingcode.ride_hailing_service.controller;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

// Properties on a subclass override the "0" from the base class: here the limit is ON (500 ms).
@TestPropertySource(properties = "app.location.min-interval-ms=500")
@AutoConfigureMockMvc
class DriverRateLimitTest extends AbstractRedisIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private StringRedisTemplate redis;

    @BeforeEach
    void cleanRedis() {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
    }

    private ResultActions send(String driverId, double lat) throws Exception {
        return mockMvc.perform(post("/drivers/" + driverId + "/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":" + lat + ",\"lng\":77.5946}"));
    }

    @Test
    void secondUpdateInsideTheIntervalGets429() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        send("d1", 12.9716).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "1"));
    }

    @Test
    void theLimitIsPerDriver() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        send("d2", 12.9716).andExpect(status().isNoContent()); // a different driver is not affected
    }

    @Test
    void rejectedUpdateDoesNotMoveTheDriver() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        send("d1", 12.9900).andExpect(status().isTooManyRequests());

        double storedLat = redis.opsForGeo().position(GEO_KEY, "d1").get(0).getY();
        assertThat(storedLat).isCloseTo(12.9716, within(0.0001)); // still the first position
    }

    @Test
    void driverMayUpdateAgainAfterTheInterval() throws Exception {
        send("d1", 12.9716).andExpect(status().isNoContent());
        // The key expires on REDIS's clock, which MutableClock cannot move: one real wait is unavoidable.
        Thread.sleep(600);
        send("d1", 12.9716).andExpect(status().isNoContent());
    }
}
```
Run:
```
./mvnw test -Dtest=DriverRateLimitTest
./mvnw test
```

### Step 5: Try it for real
Start the app (the default limit is 1000 ms) and run:
```
for i in 1 2 3 4 5; do
  curl -s -o /dev/null -w "%{http_code} " -X POST localhost:8080/drivers/d1/location \
    -H 'Content-Type: application/json' -d '{"lat":12.9716,"lng":77.5946}'
done; echo
```

## Verify

| Check                                                    | Expected result                                                                                            |
| -------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| `./mvnw test -Dtest=DriverRateLimitTest`                 | 4 tests pass (the whole class takes about 1 second longer than others because of the one wait)             |
| `./mvnw test`                                            | all earlier tests still pass (they run with the limit off)                                                 |
| The `curl` loop above                                    | `204 429 429 429 429` (if your machine is slow, a second `204` is possible when the loop crosses 1 second) |
| `curl -i -X POST ... d1/location` twice in a row         | the second shows `HTTP/1.1 429` and `Retry-After: 1`                                                       |
| `redis-cli PTTL drivers:ratelimit:d1` right after a POST | a number below 1000                                                                                        |
| Same `PTTL` one second later                             | `-2` (the key has deleted itself)                                                                          |
| POST for `d2` right after `d1` was limited               | `204`                                                                                                      |

## Experiment (2 minutes): the gate that cleans itself up
1. Run the `curl` loop and note `204 429 429 429 429`.
2. Immediately run `redis-cli PTTL drivers:ratelimit:d1` (milliseconds left, below 1000). Wait 1 second and run it again (`-2`).
3. Run `redis-cli KEYS 'drivers:ratelimit:*'`. It's empty.

**The limit:** the rate-limit keys are never in your way. They expire themselves, so a million drivers don't leave a million keys behind. The cost is one extra Redis round trip per accepted update, and one per rejected one too. At 100× traffic that's a real number to mention.

**The trap:** a client that simply retries immediately after a 429 makes things worse. It hammers the server with more rejected requests, each still costing a Redis call. The `Retry-After` header is there so a well-written client waits. For location the right client behaviour is to drop the rejected update and send the next fresh one.

## Interview points
- "I protect the ingestion endpoint with a per-driver minimum interval: one `SET key NX PX 1000` per update. `NX` means 'only if absent' and `PX` means 'delete after 1000 ms', so the check and the write are one atomic command and the key cleans itself up. A rejected update gets 429 with `Retry-After`."
- "This is a token bucket of size 1. It allows no bursts, which is fine for location because only the latest position matters. For something like API calls where bursts are normal I'd use a real token bucket (a Lua script for the atomic update) or a sliding window."
- "I keep the counter in Redis, not in each instance's memory. With 3 instances behind a round-robin balancer, a per-instance limiter would allow about 3× the limit. A shared counter costs one extra Redis round trip per update."
- "I limit per driver id, not per IP, because many drivers share one mobile carrier IP. The weakness is that the id comes from an unauthenticated URL, so someone could burn another driver's allowance. With authentication I'd take the id from the token."
- "The limiter runs first, before any write or push, so a rejected update doesn't touch Redis GEO, `lastSeen`, or the rider's stream."

**Likely follow-up:** "How does your limit work across several instances, and what are the options?"
**Short answer:** Keep the counter in a shared store, here Redis, using one atomic command so concurrent requests can't both slip through. The alternatives are a Lua script for a token bucket (bursts allowed, still atomic), limits at an API gateway in front of everything, or an approximate in-memory limit per instance when exactness isn't needed.

**Out-of-scope interview points (not built):**
- Gateway-level rate limiting: in production a gateway or load balancer (Kong, Envoy, a cloud WAF) applies limits before traffic reaches the app, and the app-level rule is a second layer.
- DDoS protection: volumetric attacks are stopped at the edge (CDN, scrubbing services), because by the time requests reach the app it is too late.
- Load shedding: when the server is overloaded it deliberately rejects low-priority work (location updates) to keep high-priority work (trip requests) alive.

## Check questions (answer in your own words)
1. Why is "check whether the key exists, then set it" wrong for a rate limiter, and what does `SET ... NX PX` do differently?
2. Why do we call the limiter before the Redis GEO write and the SSE push, and what does the test `rejectedUpdateDoesNotMoveTheDriver` prove?

I won't give the answers until you reply.

## Do-not-forget
- **`AbstractRedisIntegrationTest` now switches the limit off** for all tests, and `DriverRateLimitTest` switches it back on. Remember this when you write the integration tests in checkpoint 10.
- **`TripStreamRegistry.pushLocation` still blocks on the driver's request thread.** A slow rider can still slow a driver's POST. The rate limit reduces how often but does not remove it. That is Checkpoint 9, together with the UDP explanation.
- **The limit is 1 update per second per driver, a guess like the factor 5 in checkpoint 3.** Real apps send every 2 to 5 seconds, so 1 per second leaves jitter room.
- **Spoofable driver id.** Anyone can use another driver's allowance until authentication exists (out of scope).
- **Open from earlier:** your checkpoint 5 and 6 predictions and check questions, the rename of `AbstractRedisIntegrationTest`, and the decision about the `/drivers/nearby` debug endpoint (both in checkpoint 10).