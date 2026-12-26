# Checkpoint 3: Nearest-driver search

**What we build and why:** a search that answers "which free, recently seen drivers are closest to this point?" The trip matching in checkpoint 4 will call it. We also add a small debug endpoint so you can see it work.

Your CP2 prediction and check questions are still unanswered. They stay open, so answer them whenever you like.

## Recap
- `POST /drivers/{id}/location` validates the input and saves the position in `drivers:geo` plus the time in `drivers:lastSeen`.
- Bad input returns 400 through `ApiExceptionHandler`. Tests use a throw-away Redis from Testcontainers.
- The injected `Clock` is used in only one place so far, to stamp `lastSeen`.

## What we'll do
1. Add the `NearbyDriverResponse` DTO and `DriverSearchService`. It runs the radius query, then drops stale and busy drivers.
2. Add `GET /drivers/nearby` with validated parameters.
3. Add a `MutableClock` for tests, so we can move time without sleeping.
4. Write service tests (the stale rule, the busy rule, ordering, radius, limit) and two controller tests.
5. Run it by hand and try the experiment.

## Design decisions

Some terms first:
- **Radius query:** "give me everything within N km of this point". Redis does it with `GEOSEARCH`.
- **Stale driver:** one not seen for 30 seconds or more. **Busy driver:** one already on a trip, tracked in the Redis set `drivers:busy`. We only *read* that set today. Checkpoint 4 starts writing it.
- **Round trip:** one request and answer between our app and Redis. Each costs a little network time, so we want few of them.

| Decision                                                                                     | Alternative                                    | Why this one                                                                                                                            | Trade-off                                                                                                                                                               |
| -------------------------------------------------------------------------------------------- | ---------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `GEOSEARCH`                                                                                  | `GEORADIUS`                                    | `GEORADIUS` has been deprecated since Redis 6.2. `GEOSEARCH` is the replacement and also supports box shapes.                           | Needs Redis 6.2 or later (we run 7).                                                                                                                                    |
| Filter stale and busy **in our app** after the search                                        | A Lua script that does everything inside Redis | The rules live in readable Java and can be tested with a fake clock. Redis can't join the geo set, the hash and the set in one command. | The search may return fewer drivers than asked for (see next row).                                                                                                      |
| **Over-fetch ×5**: ask for `limit × 5` candidates, filter, then keep `limit`                 | Ask for exactly `limit`                        | If the 3 nearest are busy, asking for exactly 3 gives nothing.                                                                          | If more than 4 in 5 nearby drivers are busy or stale, we still return too few. The experiment shows this. A loop that widens the search is the fix, and it's more code. |
| Busy drivers **stay in GEO**, tracked in a separate set                                      | Remove a driver from GEO when they get a trip  | The rider needs the driver's live position during the trip (checkpoint 6).                                                              | Two structures to keep consistent.                                                                                                                                      |
| **3 round trips** total: search, `HMGET` for all `lastSeen`, `SMISMEMBER` for all busy flags | One call per candidate                         | The cost doesn't grow with the number of candidates.                                                                                    | Slightly more code.                                                                                                                                                     |
| **Missing `lastSeen` means stale**                                                           | Treat it as fresh                              | If we crashed halfway through an update, the safe default is not to match that driver. We "fail closed".                                | A broken `lastSeen` hides a driver instead of showing a wrong one.                                                                                                      |
| Stale rule: **age ≥ 30 s is stale**                                                          | "More than 30 s"                               | "Not seen for 30 seconds" reads as stale at 30.                                                                                         | The boundary is arbitrary, which is why tests use 29 s and 31 s.                                                                                                        |
| Same DTO for service and API                                                                 | A separate domain object                       | The project is small.                                                                                                                   | Service and API are coupled. Fine for now.                                                                                                                              |
| Cap `radiusKm` at 50 and `limit` at 20                                                       | No caps                                        | Nobody can ask for a huge scan.                                                                                                         | None.                                                                                                                                                                   |

**iOS comparison:** `CLLocation.distance(from:)` measures one pair of points on the phone. Redis does that for thousands of drivers at once, using a sorted index instead of a loop.

**Dependencies:** none new.

## Predict first
**Answer these before you run anything:**
1. Three drivers are 100 m, 1 km and 5 km from you, all seen just now. You search with radius 3 km and limit 5. Which come back, and in what order?
2. A driver's last update was 31 seconds ago. Is their position still stored in `drivers:geo`? Is the driver returned by the search?
3. You search with limit 1 and the single nearest driver is busy. What *should* the search return? What do you think our code will do?

## Steps

### Step 1: DTO and search service

**Mini example for the Redis commands** (type these in `redis-cli`, with a throw-away key). It uses longitude first again:

```
GEOADD cafes 77.5946 12.9716 a 77.6101 12.9352 b 77.5000 13.1000 c
GEOSEARCH cafes FROMLONLAT 77.5946 12.9716 BYRADIUS 5 km ASC COUNT 2 WITHDIST
```

It answers `a` (0 km) and `b` (about 4.4 km). `c` is about 15 km away, so it is outside the radius. `ASC` means nearest first, and `COUNT 2` is the cap.

A second pair, used for the filtering:

```
SADD drivers:busy d1                   # a Redis set: unique members, no order
SMISMEMBER drivers:busy d1 d2 d3       # 1 0 0, one call for many members
HMGET drivers:lastSeen d1 d2 d3        # many hash values in one call
```

`dto/NearbyDriverResponse.java`:

```java
package com.sunbreathingcode.ride_hailing_service.dto;

public record NearbyDriverResponse(String driverId, double distanceKm) {}
```

`service/DriverSearchService.java`:

```java
package com.sunbreathingcode.ride_hailing_service.service;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;

import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;

@Service
public class DriverSearchService {

    public static final String BUSY_KEY = "drivers:busy";
    private static final Duration STALE_AFTER = Duration.ofSeconds(30);
    private static final int OVERFETCH_FACTOR = 5; // ask Redis for 5x more than needed, some will be filtered out

    private final StringRedisTemplate redis;
    private final Clock clock;

    public DriverSearchService(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public List<NearbyDriverResponse> findNearest(double lat, double lng, double radiusKm, int limit) {
        // Round trip 1: the closest drivers inside the radius, nearest first, with their distance.
        GeoResults<GeoLocation<String>> found = redis.opsForGeo().search(
                GEO_KEY,
                GeoReference.fromCoordinate(new Point(lng, lat)), // longitude first, again
                new Distance(radiusKm, Metrics.KILOMETERS),
                GeoSearchCommandArgs.newGeoSearchArgs()
                        .includeDistance()
                        .sortAscending()
                        .limit((long) limit * OVERFETCH_FACTOR));
        if (found == null || found.getContent().isEmpty()) {
            return List.of();
        }
        List<GeoResult<GeoLocation<String>>> hits = found.getContent();

        List<Object> ids = new ArrayList<>();
        for (GeoResult<GeoLocation<String>> hit : hits) {
            ids.add(hit.getContent().getName());
        }

        // Round trips 2 and 3: lastSeen and busy flag for ALL candidates at once.
        List<Object> lastSeen = redis.opsForHash().multiGet(LAST_SEEN_KEY, ids);
        Map<Object, Boolean> busy = redis.opsForSet().isMember(BUSY_KEY, ids.toArray());

        // Keep the order (nearest first), skip stale and busy drivers, stop at 'limit'.
        List<NearbyDriverResponse> result = new ArrayList<>();
        for (int i = 0; i < hits.size() && result.size() < limit; i++) {
            String driverId = hits.get(i).getContent().getName();
            boolean isBusy = Boolean.TRUE.equals(busy.get(driverId));
            if (isStale(lastSeen.get(i)) || isBusy) {
                continue;
            }
            result.add(new NearbyDriverResponse(driverId, hits.get(i).getDistance().getValue()));
        }
        return result;
    }

    private boolean isStale(Object lastSeenMillis) {
        if (lastSeenMillis == null) {
            return true; // no timestamp = we cannot prove the driver is alive
        }
        Instant lastSeen = Instant.ofEpochMilli(Long.parseLong((String) lastSeenMillis));
        Duration age = Duration.between(lastSeen, clock.instant());
        return age.compareTo(STALE_AFTER) >= 0;
    }
}
```

### Step 2: the debug endpoint

**Mini example for validating request parameters** (not project code). The same annotations from checkpoint 2 also work on `@RequestParam`. Do **not** add `@Validated` on the class. Spring then switches to a different mechanism and a bad value would give a 500 instead of a 400.

```java
@GetMapping("/age")
String age(@RequestParam @Min(0) @Max(150) int years) { ... } // years=200 -> 400 automatically
```

`controller/DriverSearchController.java`:

```java
package com.sunbreathingcode.ride_hailing_service.controller;

import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import com.sunbreathingcode.ride_hailing_service.service.DriverSearchService;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/drivers")
public class DriverSearchController {

    private final DriverSearchService service;

    public DriverSearchController(DriverSearchService service) {
        this.service = service;
    }

    // Debug endpoint: lets us see the search. Checkpoint 4 calls the service directly.
    @GetMapping("/nearby")
    public List<NearbyDriverResponse> nearby(
            @RequestParam @DecimalMin("-85.05112878") @DecimalMax("85.05112878") double lat,
            @RequestParam @DecimalMin("-180.0") @DecimalMax("180.0") double lng,
            @RequestParam(defaultValue = "5") @DecimalMin("0.1") @DecimalMax("50") double radiusKm,
            @RequestParam(defaultValue = "5") @Min(1) @Max(20) int limit) {
        return service.findNearest(lat, lng, radiusKm, limit);
    }
}
```

### Step 3: a clock we can move in tests

**Mini example** (not project code). `Clock.fixed` from checkpoint 1 never moves. We need one that stands still until we push it:

```java
MutableClock clock = new MutableClock(Instant.parse("2026-01-01T10:00:00Z"));
service.updateLocation("d1", 12.97, 77.59);   // stamped 10:00:00
clock.advance(Duration.ofSeconds(31));        // jump to 10:00:31, no sleeping
```

`src/test/java/com/sunbreathingcode/ride_hailing_service/MutableClock.java`:

```java
package com.sunbreathingcode.ride_hailing_service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

// A Clock for tests: it stays still until we call advance().
public class MutableClock extends Clock {

    private Instant now;

    public MutableClock(Instant start) {
        this.now = start;
    }

    public void advance(Duration duration) {
        now = now.plus(duration);
    }

    @Override public Instant instant() { return now; }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
}
```

**Mini example for `@TestConfiguration` and `@Primary`** (not project code). `@Primary` means that when two beans have the same type, Spring picks this one:

```java
@TestConfiguration
class Extra {
    @Bean @Primary Clock testClock() { return Clock.fixed(...); } // wins over the real Clock bean
}
// in a test: @Import(Extra.class)
```

`src/test/java/com/sunbreathingcode/ride_hailing_service/TestClockConfig.java`:

```java
package com.sunbreathingcode.ride_hailing_service;

import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration
public class TestClockConfig {

    @Bean
    @Primary // the app has a real Clock bean too, and in tests this one wins
    public MutableClock testClock() {
        return new MutableClock(Instant.parse("2026-01-01T10:00:00Z"));
    }
}
```

### Step 4: tests

`src/test/java/com/sunbreathingcode/ride_hailing_service/service/DriverSearchServiceTest.java`:

```java
package com.sunbreathingcode.ride_hailing_service.service;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverSearchService.BUSY_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.MutableClock;
import com.sunbreathingcode.ride_hailing_service.TestClockConfig;
import com.sunbreathingcode.ride_hailing_service.dto.NearbyDriverResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

@Import(TestClockConfig.class)
class DriverSearchServiceTest extends AbstractRedisIntegrationTest {

    // The search point. 0.001 degrees of latitude is about 111 metres.
    private static final double LAT = 12.9716;
    private static final double LNG = 77.5946;

    @Autowired private DriverLocationService locationService;
    @Autowired private DriverSearchService searchService;
    @Autowired private StringRedisTemplate redis;
    @Autowired private MutableClock clock;

    @BeforeEach
    void cleanRedis() {
        redis.delete(List.of(GEO_KEY, LAST_SEEN_KEY, BUSY_KEY));
    }

    // Puts a driver north of the search point. Offsets: 0.001 = 111 m, 0.01 = 1.1 km, 0.05 = 5.6 km.
    private void driverAt(String id, double latOffset) {
        locationService.updateLocation(id, LAT + latOffset, LNG);
    }

    private List<String> idsFound(double radiusKm, int limit) {
        return searchService.findNearest(LAT, LNG, radiusKm, limit).stream()
                .map(NearbyDriverResponse::driverId)
                .toList();
    }

    @Test
    void returnsNearestFirst() {
        driverAt("far", 0.05);
        driverAt("near", 0.001);
        driverAt("mid", 0.01);

        assertThat(idsFound(10, 5)).containsExactly("near", "mid", "far");
    }

    @Test
    void ignoresDriversOutsideTheRadius() {
        driverAt("near", 0.001);
        driverAt("mid", 0.01);
        driverAt("far", 0.05); // 5.6 km

        assertThat(idsFound(3, 5)).containsExactly("near", "mid");
    }

    @Test
    void returnsAtMostLimit() {
        driverAt("near", 0.001);
        driverAt("mid", 0.01);
        driverAt("far", 0.05);

        assertThat(idsFound(10, 2)).containsExactly("near", "mid");
    }

    @Test
    void skipsStaleDrivers() {
        driverAt("old", 0.0005);                 // seen at 10:00:00
        clock.advance(Duration.ofSeconds(31));   // now 10:00:31, "old" is 31 s old
        driverAt("fresh", 0.001);                // seen just now

        assertThat(idsFound(10, 5)).containsExactly("fresh");
    }

    @Test
    void keepsDriverSeenJustUnder30Seconds() {
        driverAt("d1", 0.001);
        clock.advance(Duration.ofSeconds(29));

        assertThat(idsFound(10, 5)).containsExactly("d1");
    }

    @Test
    void skipsBusyDrivers() {
        driverAt("busy-driver", 0.001);
        driverAt("free-driver", 0.01);
        redis.opsForSet().add(BUSY_KEY, "busy-driver");

        assertThat(idsFound(10, 5)).containsExactly("free-driver");
    }

    @Test
    void treatsDriverWithoutLastSeenAsStale() {
        driverAt("ghost", 0.001);
        redis.opsForHash().delete(LAST_SEEN_KEY, "ghost"); // simulates a half-written update

        assertThat(idsFound(10, 5)).isEmpty();
    }
}
```

`src/test/java/com/sunbreathingcode/ride_hailing_service/controller/DriverSearchControllerTest.java`:

```java
package com.sunbreathingcode.ride_hailing_service.controller;

import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.GEO_KEY;
import static com.sunbreathingcode.ride_hailing_service.service.DriverLocationService.LAST_SEEN_KEY;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.service.DriverLocationService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class DriverSearchControllerTest extends AbstractRedisIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private DriverLocationService locationService;
    @Autowired private StringRedisTemplate redis;

    @BeforeEach
    void cleanRedis() {
        redis.delete(List.of(GEO_KEY, LAST_SEEN_KEY));
    }

    @Test
    void returnsNearbyDriversAsJson() throws Exception {
        locationService.updateLocation("driver-1", 12.9726, 77.5946);

        mockMvc.perform(get("/drivers/nearby").param("lat", "12.9716").param("lng", "77.5946"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].driverId").value("driver-1"));
    }

    @Test
    void radiusAboveMaximumReturns400() throws Exception {
        mockMvc.perform(get("/drivers/nearby")
                        .param("lat", "12.9716").param("lng", "77.5946").param("radiusKm", "500"))
                .andExpect(status().isBadRequest());
    }
}
```

### Step 5: run

```bash
docker compose up -d
./mvnw test
./mvnw spring-boot:run          # second terminal
```

Add three drivers (third terminal, any shell). Offsets from the search point 12.9716 are 111 m, 1.1 km and 5.6 km:

```bash
for d in "near 12.9726" "mid 12.9816" "far 13.0216"; do
  set -- $d
  curl -s -X POST localhost:8080/drivers/$1/location \
    -H 'Content-Type: application/json' -d "{\"lat\":$2,\"lng\":77.5946}"
done

curl 'localhost:8080/drivers/nearby?lat=12.9716&lng=77.5946&radiusKm=3&limit=5'
```

Run the `curl ... nearby` lines within 30 seconds of the three posts, because after that the drivers count as stale.

## Verify

| Check             | Command                                                                                                | Expected                                                                    |
| ----------------- | ------------------------------------------------------------------------------------------------------ | --------------------------------------------------------------------------- |
| Tests             | `./mvnw test`                                                                                          | 16 tests (7 from checkpoint 2, plus 7 service and 2 controller), 0 failures |
| Radius and order  | the `curl ... radiusKm=3` above                                                                        | `near` (about 0.11 km) then `mid` (about 1.1 km). `far` is missing.         |
| Wider radius      | same with `radiusKm=10`                                                                                | `near`, `mid`, `far`                                                        |
| Busy filter       | `docker exec ride-redis redis-cli SADD drivers:busy near`, then search again with a fresh update first | `near` is gone                                                              |
| Stale filter      | `docker exec ride-redis redis-cli HSET drivers:lastSeen mid 1`, then search                            | `mid` is gone (its time is 1970)                                            |
| Natural stale     | wait 30 s, then search                                                                                 | `[]`                                                                        |
| Bad radius        | `curl -i 'localhost:8080/drivers/nearby?lat=12.97&lng=77.59&radiusKm=500'`                             | `400`                                                                       |
| Missing parameter | `curl -i 'localhost:8080/drivers/nearby?lng=77.59'`                                                    | `400`                                                                       |

## Experiment (2 minutes): "filter after limit" returns nothing
Reset the dev Redis, which holds only our test data: `docker exec ride-redis redis-cli FLUSHALL`. Then:

```bash
# 5 busy drivers very close to the search point, and 1 free driver 1.1 km away
for i in 1 2 3 4 5; do
  curl -s -X POST localhost:8080/drivers/busy-$i/location \
    -H 'Content-Type: application/json' -d "{\"lat\":12.971$i,\"lng\":77.5946}"
done
curl -s -X POST localhost:8080/drivers/free-1/location \
  -H 'Content-Type: application/json' -d '{"lat":12.9816,"lng":77.5946}'
docker exec ride-redis redis-cli SADD drivers:busy busy-1 busy-2 busy-3 busy-4 busy-5

curl 'localhost:8080/drivers/nearby?lat=12.9716&lng=77.5946&radiusKm=3&limit=1'
curl 'localhost:8080/drivers/nearby?lat=12.9716&lng=77.5946&radiusKm=3&limit=2'
```

Expected result:
- `limit=1` returns `[]`. Redis returned the 5 closest, all busy, and the free driver was never fetched.
- `limit=2` returns `free-1`. A bigger limit fetches more candidates.

An empty answer when a free driver exists is a real bug in a ride-hailing app. The simple fix is a bigger factor. The proper fix is to widen the search until we have enough or hit the maximum radius. Say that in an interview.

## Interview points
- "Redis stores drivers in a sorted set whose score is a geohash. `GEOSEARCH ... BYRADIUS ... ASC COUNT n` returns the nearest n inside a radius. I always set COUNT and a maximum radius, because the cost grows with the number of drivers inside the searched area."
- "Redis can't join the geo set with the busy set and the freshness hash, so I do three round trips total: search, one `HMGET`, one `SMISMEMBER`. The cost stays constant however many candidates there are."
- "I over-fetch by 5 times and filter in code, so busy or stale drivers don't shrink the answer. If most nearby drivers are busy it can still return too few, so I'd add a widening loop."
- "A driver with no `lastSeen` counts as stale. I fail closed, so a half-written update never matches a driver."
- "The stale rule uses an injected `Clock`. In tests I advance a `MutableClock`, so there's no `Thread.sleep` and no flaky timing."

**Out-of-scope interview points** (not built):
- Geohash vs quadtree vs S2 or H3 cells: how real systems index space, and why Uber built H3 (hexagons have uniform neighbour distance).
- Straight-line vs road distance: the nearest driver by distance may be 20 minutes away across a river, so real systems use a maps/ETA service to rank the shortlist.
- Sharding the geo index by city or region, so no single Redis holds every driver.

**Likely follow-up:** "How does Redis find nearby drivers without scanning all of them?"
**Short answer:** Each position is converted to a geohash number, and nearby places have close numbers. Redis works out the centre cell and its 8 neighbours, reads those number ranges from the sorted set (which is fast), and then checks the true distance of only those candidates.

## Check questions (answer in your own words)
1. Why do we ask Redis for `limit × 5` drivers when the caller wants `limit`? What is the downside?
2. A driver's phone dies at 10:00:00. At 10:00:45 their position is still stored in `drivers:geo`. Why is this driver never returned by the search?

Send me what you think and I'll help you tighten it. If you're stuck, ask for smaller hints.

## Do-not-forget
- Nothing writes `drivers:busy` yet. Checkpoint 4 adds drivers on matching and checkpoint 5 removes them on completion or cancel. Anything you `SADD` by hand stays until you `DEL` it.
- Stale entries are never deleted from `drivers:geo` or `drivers:lastSeen`. They are ignored, not cleaned up, so the data grows. This comes back as a "what I'd change at 100× traffic" point.
- `/drivers/nearby` is a debug endpoint with no authentication. We decide in checkpoint 9 whether to keep it.
- `MutableClock` and `TestClockConfig` come back in checkpoints 5 and 9.
- The factor 5 is a guess, not a measured number.
- `./mvnw test` still needs the compose Postgres running until checkpoint 4.
- The checkpoint 2 prediction and check questions are still open.