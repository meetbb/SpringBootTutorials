# Checkpoint 6: Live updates with Server-Sent Events

**What we're building:** `GET /trips/{id}/stream` keeps one HTTP connection open to the rider, and every time the assigned driver posts a location, the server pushes it down that connection. The alternative is the rider's app asking again and again.

I only read your files. Nothing has been edited.

## Recap
- A trip moves through REQUESTED, MATCHED, DRIVER_ARRIVED, IN_PROGRESS and then COMPLETED or CANCELLED, with invalid moves returning 409 and retries being safe.
- The driver is freed in Redis when the trip ends, and `@Version` conflicts return 409.
- `POST /drivers/{id}/location` writes to Redis GEO and `lastSeen`, and has no idea that anyone is watching.

## What we'll do
1. Create the `realtime` package: an event record and `TripStreamRegistry`, which holds the open connections.
2. Add `TripService.openLocationStream` and `GET /trips/{id}/stream`.
3. Push from `DriverLocationService.updateLocation` when a rider is watching.
4. End the stream from `TripService.transition` when the trip finishes.
5. Write the stream tests, then try it with `curl -N`.

## Design decisions

**Why push instead of poll.**
- **Simplest alternative, polling:** the app calls `GET /trips/{id}` every 2 seconds. It works through every proxy and needs no new code, but most answers are "nothing changed", and the rider sees the car up to 2 seconds late. 100,000 riders mean 50,000 requests per second of mostly nothing.
- **Chosen, SSE (Server-Sent Events):** the client opens one long HTTP request and the server writes small text messages into it whenever it wants. It's one-way (server to client), plain HTTP, and the browser or `URLSession` handles it.
- **Trade-off:** one open connection per rider (memory and file descriptors), and a message sent while the rider is disconnected is lost.

**The registry is keyed by `driverId`, not `tripId`.** The location endpoint only knows the driver. If the key was the trip, every driver update would need a Postgres query ("which trip is this driver on?"), thousands of times per second. With the driver as the key, a push is one in-memory map lookup. When nobody is watching, which is almost always, it costs almost nothing. The trade-off is that the registry holds one connection per driver, and a second viewer of the same driver replaces the first (explained in the experiment).

**Where the push is triggered.**
- **Option A, direct call from `DriverLocationService`:** chosen. It's simple and easy to follow.
- **Option B, Spring application events:** decouples the two classes, but runs on the same thread by default and adds a concept.
- **Option C, a queue or Redis pub/sub:** correct at scale. Checkpoints 7 and 8 replace this single call with it.

**A failed push must never fail the driver's request.** All exceptions are caught inside the registry. The driver's phone shouldn't get a 500 because the rider's phone lost signal.

**Close the stream before freeing the driver.** Driver `d1` finishes trip A. If we free `d1` first, trip B could claim `d1` and its rider subscribes, and then our delayed "close A" would kill B's stream. So the order is: end the stream, then release the driver.

**Reconnects.** SSE clients reconnect on their own and send a `Last-Event-ID` header. We ignore it, because only the latest position matters. The next driver update replaces anything that was missed. If we sent history (a trip route), we would need event ids and a buffer.

**iOS comparison:** the client side is `URLSession.shared.bytes(for:)`, then `for try await line in bytes.lines` and parsing `data:` lines. The registry plays the role of a Combine `PassthroughSubject` per driver.

## New concepts, in tiny examples

**1. `SseEmitter`, a handle to an open response.**
```java
// Standalone: a controller that keeps clients connected and pushes to them later
@RestController
class TickController {
    private final List<SseEmitter> clients = new CopyOnWriteArrayList<>();

    @GetMapping(value = "/ticks", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(60_000L);       // give up after 60 seconds
        clients.add(emitter);
        emitter.onCompletion(() -> clients.remove(emitter)); // client left or we finished
        return emitter; // returns at once. No thread waits: the connection stays open.
    }

    void broadcast(String text) throws IOException {   // called from ANY thread
        for (SseEmitter e : clients) e.send(text);
    }
}
```

**2. What goes over the wire.** Each event is lines of text, ended by a blank line:
```
event: location
data: {"lat":12.98,"lng":77.6}

```

**3. `ConcurrentHashMap` atomic operations.** Several request threads touch the same map.
```java
Map<String, String> map = new ConcurrentHashMap<>();
map.put("d1", "A");
map.remove("d1", "B"); // removes ONLY if the value is still "B": here it is "A", so nothing happens
map.remove("d1", "A"); // removes it
```
`remove(key, value)` is how an old connection cleans up without deleting its newer replacement.

**4. `ResponseStatusException`.** It's a built-in exception that carries an HTTP status, so we need no new class: `throw new ResponseStatusException(HttpStatus.CONFLICT, "message")`.

## Predict first (answer before you run anything)
1. When a driver posts a location, which thread writes the bytes to the rider's connection: a thread dedicated to that rider, or the thread that is handling the driver's POST? What follows from that if the rider's phone is very slow?
2. A rider's phone drops off the network without closing the connection. When does the server find out?
3. Why do we key the registry by `driverId` and not by `tripId`?

Reply with your guesses and I'll check them before you continue. The steps are below so you can read ahead.

## Steps

### Step 1: The `realtime` package
`realtime/DriverLocationEvent.java`:
```java
package com.sunbreathingcode.ride_hailing_service.realtime;

// What the rider receives for every position. Only the latest matters, so no history.
public record DriverLocationEvent(double lat, double lng) {
}
```
`realtime/TripStreamRegistry.java`:
```java
package com.sunbreathingcode.ride_hailing_service.realtime;

import com.sunbreathingcode.ride_hailing_service.model.TripStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class TripStreamRegistry {

    private static final long TIMEOUT_MS = 30 * 60 * 1000L; // 30 minutes, then the client reconnects

    // key = driverId, value = the rider's open connection.
    // Many request threads use this map at once, so it must be a ConcurrentHashMap.
    private final ConcurrentHashMap<String, SseEmitter> emitters = new ConcurrentHashMap<>();

    public SseEmitter subscribe(String driverId) {
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        // remove(key, value): delete ONLY this connection, never a newer one for the same driver.
        emitter.onCompletion(() -> emitters.remove(driverId, emitter));
        emitter.onError(e -> emitters.remove(driverId, emitter));
        emitter.onTimeout(emitter::complete); // end the response cleanly after the timeout

        SseEmitter previous = emitters.put(driverId, emitter);
        if (previous != null) {
            previous.complete(); // a new connection replaces the old one (app reconnected)
        }
        return emitter;
    }

    // Called on EVERY driver location update, so the "nobody is watching" case must be cheap.
    public void pushLocation(String driverId, double lat, double lng) {
        SseEmitter emitter = emitters.get(driverId);
        if (emitter == null) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("location")
                    .data(new DriverLocationEvent(lat, lng), MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            // The rider's connection is broken. Forget it, and never fail the driver's request.
            log.debug("Stream for driver {} is gone: {}", driverId, e.toString());
            emitters.remove(driverId, emitter);
        }
    }

    public void close(String driverId, TripStatus finalStatus) {
        SseEmitter emitter = emitters.remove(driverId);
        if (emitter == null) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name("trip-ended").data(finalStatus.name()));
        } catch (Exception e) {
            log.debug("Could not send trip-ended to driver {}'s rider: {}", driverId, e.toString());
        } finally {
            emitter.complete();
        }
    }
}
```

### Step 2: Subscribe endpoint
Add this to `TripService`. It needs `TripStreamRegistry tripStreams` as a new `private final` field, which Lombok adds to the constructor. It also needs the imports `TripStreamRegistry`, `SseEmitter`, `ResponseStatusException` and `HttpStatus`.
```java
// Only a trip with a driver and not yet finished has anything to stream.
public SseEmitter openLocationStream(UUID tripId) {
    Trip trip = tripRepository.findById(tripId).orElseThrow(() -> new TripNotFoundException(tripId));
    boolean live = trip.getStatus() == TripStatus.MATCHED
            || trip.getStatus() == TripStatus.DRIVER_ARRIVED
            || trip.getStatus() == TripStatus.IN_PROGRESS;
    if (!live) {
        throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Trip " + tripId + " is " + trip.getStatus() + ": there is no driver to follow");
    }
    return tripStreams.subscribe(trip.getDriverId());
}
```
Add this to `TripController` (imports `MediaType`, `SseEmitter`):
```java
// 'produces' tells Spring this response is an endless text/event-stream, not JSON.
@GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public SseEmitter stream(@PathVariable UUID id) {
    return tripService.openLocationStream(id);
}
```

### Step 3: Push from ingestion
In `DriverLocationService`, add a field next to the others and one line at the end of `updateLocation`:
```java
private final TripStreamRegistry tripStreams;   // import ...realtime.TripStreamRegistry

public void updateLocation(String driverId, double lat, double lng) {
    redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), driverId);
    redis.opsForHash().put(LAST_SEEN_KEY, driverId, String.valueOf(clock.millis()));
    tripStreams.pushLocation(driverId, lat, lng); // one map lookup unless a rider is watching
}
```

### Step 4: End the stream with the trip
In `TripService.transition`, put `close` **before** `release`. Replace the last block with:
```java
boolean tripEnded = target == TripStatus.COMPLETED || target == TripStatus.CANCELLED;
if (tripEnded && saved.getDriverId() != null) {
    // Order matters: tell the rider first, THEN free the driver.
    // Otherwise a new trip could claim this driver and subscribe before we close the old stream.
    tripStreams.close(saved.getDriverId(), saved.getStatus());
    driverClaimService.release(saved.getDriverId());
}
return saved;
```

### Step 5: Tests
`controller/TripStreamTest.java`. It uses the same base class and clean-up as your other trip tests.
```java
package com.sunbreathingcode.ride_hailing_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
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
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

@AutoConfigureMockMvc
class TripStreamTest extends AbstractRedisIntegrationTest {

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

    private void driverAt(double lat, double lng) throws Exception {
        mockMvc.perform(post("/drivers/driver-1/location")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":" + lat + ",\"lng\":" + lng + "}")).andExpect(status().isNoContent());
    }

    private UUID matchedTrip() throws Exception {
        driverAt(12.9720, 77.5950);
        mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"rider-1\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}")
        ).andExpect(status().isCreated());
        return tripRepository.findAll().get(0).getId();
    }

    @Test
    void riderReceivesTheDriversNextLocation() throws Exception {
        UUID tripId = matchedTrip();

        // The request does not finish: "async started" means the connection is open and waiting.
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        driverAt(12.9800, 77.6000); // the driver moves

        // The push is written on the same thread as the driver's POST, so it is already there.
        assertThat(stream.getResponse().getContentAsString()).contains("location").contains("12.98");
    }

    @Test
    void streamEndsWhenTheTripCompletes() throws Exception {
        UUID tripId = matchedTrip();
        MvcResult stream = mockMvc.perform(get("/trips/" + tripId + "/stream"))
                .andExpect(request().asyncStarted()).andReturn();

        mockMvc.perform(post("/trips/" + tripId + "/arrive")).andExpect(status().isOk());
        mockMvc.perform(post("/trips/" + tripId + "/start")).andExpect(status().isOk());
        mockMvc.perform(post("/trips/" + tripId + "/complete")).andExpect(status().isOk());

        assertThat(stream.getResponse().getContentAsString()).contains("trip-ended").contains("COMPLETED");
    }

    @Test
    void tripWithoutADriverCannotBeStreamed() throws Exception {
        // No driver is registered, so the trip stays REQUESTED.
        mockMvc.perform(post("/trips")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":\"rider-1\",\"pickupLat\":12.9716,\"pickupLng\":77.5946}"));
        UUID tripId = tripRepository.findAll().get(0).getId();

        mockMvc.perform(get("/trips/" + tripId + "/stream")).andExpect(status().isConflict());
    }

    @Test
    void unknownTripReturns404() throws Exception {
        mockMvc.perform(get("/trips/" + UUID.randomUUID() + "/stream")).andExpect(status().isNotFound());
    }
}
```
Run:
```
./mvnw test -Dtest=TripStreamTest
./mvnw test
```
If the first stream test fails with empty content, paste me the failure. MockMvc's handling of async responses is the part I can't check without running it.

## Verify

| Check                                                             | Expected result                                                            |
| ----------------------------------------------------------------- | -------------------------------------------------------------------------- |
| `./mvnw test -Dtest=TripStreamTest`                               | 4 tests pass                                                               |
| `./mvnw test`                                                     | all earlier tests still pass                                               |
| `curl -N localhost:8080/trips/<id>/stream` on a MATCHED trip      | the command hangs and prints nothing (this is correct)                     |
| While it hangs, `POST /drivers/d1/location` from another terminal | the curl terminal prints `event:location` and `data:{"lat":...,"lng":...}` |
| `GET /trips/<id>/stream` on a REQUESTED trip                      | 409                                                                        |
| Complete the trip while curl is connected                         | curl prints `event:trip-ended`, then exits                                 |

## Experiment (2 minutes): newest connection wins
1. Make one driver and one trip: `POST /drivers/d1/location`, then `POST /trips`. Get the trip id with `select id from trip`.
2. Terminal A: `curl -N localhost:8080/trips/<id>/stream`.
3. Terminal B: the same command.
4. Terminal C: `POST /drivers/d1/location`.

Look for these two things:
- **The limit:** terminal A ended the moment B connected, and only B gets the update. One connection per driver, newest wins. Two family members following the same ride would kick each other out. A list of emitters per driver would fix it.
- **The trap:** in `pushLocation`, `emitter.send(...)` runs on the **driver's** request thread. If B's network is very slow and its send buffer is full, `send` blocks, and the driver's location POST waits with it. One slow rider slows a driver's ingestion. Checkpoint 8 fixes that with bounded buffers and "latest wins".

## Interview points
- "Polling wastes requests and adds latency. SSE keeps one HTTP connection open, and the server writes only when something changes. It's plain HTTP, one-way, and clients reconnect by themselves. I'd choose SSE when only the server talks."
- "`SseEmitter` doesn't hold a thread. The request thread returns, and the connection stays open. Pushes are written by whatever thread has the news. That's why I keep the registry in a `ConcurrentHashMap`."
- "I key the registry by `driverId` so the hot path (every driver update) is one in-memory lookup and no database query. When nobody is watching, a push costs almost nothing."
- "A push failure must never fail the driver's request. I catch everything inside the registry and drop the dead connection. I also set an emitter timeout and clean up on completion, timeout and error, so I don't leak connections."
- "Only the latest position matters, so I don't replay missed events on reconnect. If I needed history, I'd attach an event id to each event and honour `Last-Event-ID`, with a short buffer."

**Likely follow-up:** "You have two servers. The rider is connected to server A, and the driver's update arrives at server B. What happens?"
**Short answer:** Nothing reaches the rider, because the registry is in server A's memory only. The fix is a shared channel, such as Redis pub/sub: B publishes the update, every server receives it, and the one holding that rider's connection writes it. That is checkpoint 7.

**Out-of-scope interview points (not built):**
- Mobile push (APNs/FCM): when the app is in the background iOS suspends the connection, so SSE can't wake the app. Use push notifications for big events like "driver arrived".
- Battery: a radio held open and a location update every second drain batteries. Real apps lower the update rate when the screen is off.
- Smoothing and interpolation: the app moves the car icon smoothly between positions that arrive every few seconds.

## Check questions (answer in your own words)
1. Which thread writes the location event to the rider's connection, and what is the risk if the rider's phone is very slow?
2. Why do we call `tripStreams.close(...)` before `driverClaimService.release(...)`? What goes wrong in the other order?

I won't give the answers until you reply.

## Do-not-forget
- **No initial position:** the rider sees nothing until the driver's next update. Sending the last known position on connect (one `GEOPOS` call) would fix it. I left it out to keep the scope small.
- **The registry is in memory:** a restart drops every stream, and it doesn't work across several servers (checkpoint 7).
- **Slow-consumer blocking** is real and gets fixed in checkpoint 8.
- **The endpoint has no authentication:** anyone with a trip UUID can follow the driver. Auth is out of scope. Say it out loud in an interview.
- **Duplicate helper code:** `matchedTrip()` and the clean-up are now copied in three test classes. We tidy that in checkpoint 9, along with the base class rename.
- **Still open from checkpoint 5:** your predictions and the two check questions. We still owe those.