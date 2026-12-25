# Checkpoint 7: The same feature with WebSocket (STOMP)

**What we're building:** a second way for the rider to receive the driver's position, over a WebSocket using the STOMP protocol, so you can compare it with SSE and explain how both scale to several servers. Scaling is explained, not built.

I only read your files. Nothing has been edited.

## Recap
- `GET /trips/{id}/stream` keeps an SSE connection open, and `TripStreamRegistry` (in memory, keyed by `driverId`) holds the open connections.
- Every driver location POST calls `pushLocation`, which does one map lookup and writes to the rider if one is watching.
- The stream ends with `trip-ended` when the trip completes or is cancelled, and a failed push never fails the driver's request.

## What we'll do
1. Add the WebSocket dependency and a `WebSocketConfig`.
2. Add `StompLocationPublisher`, which sends each position to a topic.
3. Call it from `DriverLocationService`, next to the SSE push.
4. Write a real STOMP client test.
5. Run the handshake check, then the two-instance experiment that shows the scaling problem.

## Design decisions

**Add WebSocket next to SSE and don't replace it.** The map says "rebuild the live update over WebSocket" so you can compare them. Both stay.

**Dependency.** This checkpoint needs `spring-boot-starter-websocket`. It was in the approved map, but your rule is "ask first", so this is your confirmation point. If you'd rather not add it, tell me and we'll make this checkpoint explanation-only.

**SSE or WebSocket?**

|                            | SSE                   | WebSocket                                              |
| -------------------------- | --------------------- | ------------------------------------------------------ |
| Direction                  | server to client only | both directions                                        |
| Protocol                   | plain HTTP            | upgraded connection (HTTP `101`, then its own framing) |
| Reconnect                  | built into clients    | you write it                                           |
| Proxies and load balancers | work as normal        | need WebSocket support and longer timeouts             |
| Binary data                | no (text only)        | yes                                                    |
| Complexity                 | low                   | higher                                                 |

For a one-way location feed to the rider, SSE is enough. WebSocket pays off when the client also talks back often: a driver app that sends location and receives ride offers on one connection, chat, or a multiplayer game. Say that in the interview.

**Raw WebSocket or STOMP on top of it?**
- **Raw WebSocket:** you only get messages. You'd write your own "who wants what" registry, which is what we did for SSE.
- **STOMP** (Simple Text Oriented Messaging Protocol): a small text protocol on top of WebSocket that adds destinations (like `/topic/drivers/d1/location`), `SUBSCRIBE` and `SEND`. A broker handles the fan-out, so we don't write a registry.
- **Cost:** iOS has no built-in STOMP client. You'd use a library or write the frames by hand over `URLSessionWebSocketTask`. In an interview, say "STOMP is for convenience and a raw WebSocket would also work."

**Simple in-memory broker or an external one.**
- **Chosen, the simple broker** (`enableSimpleBroker`): it lives in the JVM. It's one line to configure, but it has the same single-server limit as our registry.
- **External broker relay** (RabbitMQ or ActiveMQ with STOMP support): servers share subscriptions, so multi-server works. It adds infrastructure to run.
- Redis is **not** a STOMP broker. That's why the Redis approach in the scaling section is a backplane, not a replacement.

**Topic keyed by `driverId`**, the same reason as in checkpoint 6 (no database query on the hot path). This is a **security step backwards**. With SSE the unguessable trip UUID acted as a ticket. Here anyone who guesses `driver-1` can subscribe to that driver. Fixing it means a subscribe-time check, such as a `ChannelInterceptor` that verifies the trip. Auth is out of scope, so I'll flag it and not build it.

**Slow consumers are handled differently.** `convertAndSend` doesn't write to the rider's socket on the driver's request thread. It hands the message to the broker's outbound channel, and another thread writes it. The driver's POST no longer blocks on a slow rider, so this fixes the trap from checkpoint 6. Spring also disconnects a WebSocket client whose send takes over 10 seconds or whose buffer passes 512 KB (the defaults for `sendTimeLimit` and `sendBufferSizeLimit`). Checkpoint 8 comes back to this.

## New concepts, in tiny examples

**1. STOMP frames are text.** The rider's app sends this after connecting:
```
SUBSCRIBE
id:sub-0
destination:/topic/drivers/d1/location

^@
```
And the server sends this back every time the driver moves:
```
MESSAGE
destination:/topic/drivers/d1/location
subscription:sub-0
content-type:application/json

{"lat":12.98,"lng":77.6}^@
```
(`^@` is the null byte that ends a frame.) The client declares what it wants once, and the broker pushes every matching message.

**2. Configuring STOMP in Spring.**
```java
// Standalone
@Configuration
@EnableWebSocketMessageBroker                      // switches STOMP support on
class Config implements WebSocketMessageBrokerConfigurer {
    public void registerStompEndpoints(StompEndpointRegistry r) {
        r.addEndpoint("/ws");                      // the URL clients open a WebSocket to
    }
    public void configureMessageBroker(MessageBrokerRegistry r) {
        r.enableSimpleBroker("/topic");            // in-memory broker for destinations under /topic
    }
}
// anywhere else: messagingTemplate.convertAndSend("/topic/news", "hello");  -> all subscribers get it
```

**3. Publish and subscribe in one idea.** The publisher says "here's a message for topic X". It does not know who is listening. If nobody is, the message disappears. That is why the hot path stays cheap.

## Predict first (answer before you run anything)
1. A WebSocket starts as a normal HTTP request, and the server answers `101`. What does that code mean, and what is different about the connection afterwards?
2. The rider is connected to server A. The driver's location POST is load-balanced to server B. With the code we have now, does the rider get the update? Why or why not?
3. Suppose we fix that with a Redis pub/sub channel, and the rider's server restarts for 2 seconds. What happens to the updates published in those 2 seconds?

Reply with your guesses and I'll check them before you continue. The steps are below so you can read ahead.

## Steps

### Step 1: Dependency and config
Add to `pom.xml`:
```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-websocket</artifactId>
</dependency>
```
`config/WebSocketConfig.java`:
```java
package com.sunbreathingcode.ride_hailing_service.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // The rider's app opens ws://host:8080/ws. A native client sends no Origin header, so no CORS setup is needed.
        registry.addEndpoint("/ws");
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        // In-memory broker. One JVM only: see "Design decisions" and the scaling section.
        registry.enableSimpleBroker("/topic");
    }
}
```

### Step 2: The publisher
`realtime/StompLocationPublisher.java`:
```java
package com.sunbreathingcode.ride_hailing_service.realtime;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class StompLocationPublisher {

    private final SimpMessagingTemplate messagingTemplate;

    public void publish(String driverId, double lat, double lng) {
        try {
            // Fire and forget: the broker finds the subscribers. With none, the message is simply dropped.
            messagingTemplate.convertAndSend("/topic/drivers/" + driverId + "/location",
                    new DriverLocationEvent(lat, lng));
        } catch (RuntimeException e) {
            // As with SSE: a broken push must never fail the driver's request.
            log.debug("STOMP publish for driver {} failed: {}", driverId, e.toString());
        }
    }
}
```

### Step 3: Call it from ingestion
In `DriverLocationService`, add the field and one line:
```java
private final StompLocationPublisher stompPublisher;   // import ...realtime.StompLocationPublisher

public void updateLocation(String driverId, double lat, double lng) {
    redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), driverId);
    redis.opsForHash().put(LAST_SEEN_KEY, driverId, String.valueOf(clock.millis()));
    tripStreams.pushLocation(driverId, lat, lng);   // SSE
    stompPublisher.publish(driverId, lat, lng);     // WebSocket (STOMP)
}
```

### Step 4: Test with a real STOMP client
A real WebSocket needs a real port, so this test uses `RANDOM_PORT`. The annotation on the subclass overrides the one in your base class, and the containers are still shared. `controller/TripStompTest.java`:
```java
package com.sunbreathingcode.ride_hailing_service.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sunbreathingcode.ride_hailing_service.AbstractRedisIntegrationTest;
import com.sunbreathingcode.ride_hailing_service.model.Trip;
import com.sunbreathingcode.ride_hailing_service.repository.TripRepository;
import com.sunbreathingcode.ride_hailing_service.service.DriverLocationService;
import com.sunbreathingcode.ride_hailing_service.service.TripService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

// RANDOM_PORT starts a real server, because a WebSocket cannot go through MockMvc.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TripStompTest extends AbstractRedisIntegrationTest {

    @Value("${local.server.port}") private int port;
    @Autowired private DriverLocationService driverLocationService;
    @Autowired private TripService tripService;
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

    @Test
    void riderReceivesLocationOverStomp() throws Exception {
        driverLocationService.updateLocation("driver-1", 12.9720, 77.5950);
        Trip trip = tripService.requestTrip("rider-1", 12.9716, 77.5946);
        assertThat(trip.getDriverId()).isEqualTo("driver-1");

        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new StringMessageConverter()); // read the JSON as plain text
        StompSession session = client
                .connectAsync("ws://localhost:" + port + "/ws", new StompSessionHandlerAdapter() { })
                .get(5, TimeUnit.SECONDS);

        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        session.subscribe("/topic/drivers/driver-1/location", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                received.add((String) payload);
            }
        });

        // SUBSCRIBE travels asynchronously, so an update sent too early would be dropped.
        // We keep sending until the first message arrives (at most about 5 seconds).
        String first = null;
        for (int i = 0; i < 20 && first == null; i++) {
            driverLocationService.updateLocation("driver-1", 12.9800, 77.6000);
            first = received.poll(250, TimeUnit.MILLISECONDS);
        }

        assertThat(first).contains("12.98");
        session.disconnect();
    }
}
```
Run:
```
./mvnw test -Dtest=TripStompTest
./mvnw test
```
If you see a `MessageConversionException` or a context startup error in your older MockMvc tests, paste it to me. Those are the two spots where Boot 4 and Jackson 3 might surprise us, and I can't check them without running.

### Step 5: Handshake check
Start the app and run:
```
curl -i -N -H "Connection: Upgrade" -H "Upgrade: websocket" \
  -H "Sec-WebSocket-Version: 13" -H "Sec-WebSocket-Key: SGVsbG8sIHdvcmxkIQ==" \
  http://localhost:8080/ws
```
You should see `HTTP/1.1 101` and then the command hangs. Press Ctrl-C.

## Verify

| Check                                        | Expected result                                        |
| -------------------------------------------- | ------------------------------------------------------ |
| `./mvnw test -Dtest=TripStompTest`           | 1 test passes                                          |
| `./mvnw test`                                | everything passes, including the SSE and MockMvc tests |
| The `curl` handshake above                   | `HTTP/1.1 101` with `Upgrade: websocket`               |
| Same `curl` without the `Upgrade` headers    | not a 101 (a 4xx or an error body)                     |
| SSE from checkpoint 6 (`curl -N .../stream`) | still works                                            |

## Experiment (2 minutes): connections are not shared
State is shared (Postgres and Redis), but open connections live inside one JVM. Start a second instance on another port, with the same containers:
```
./mvnw spring-boot:run -Dspring-boot.run.arguments=--server.port=8081
```
1. Make a driver and a MATCHED trip on 8080, and get the trip id with `select id from trip`.
2. Terminal A: `curl -N localhost:8080/trips/<id>/stream`.
3. Terminal B: `curl -X POST localhost:8081/drivers/d1/location -H 'Content-Type: application/json' -d '{"lat":12.98,"lng":77.6}'` (the update goes to **8081**).
4. Look at terminal A: nothing arrives. Check Redis, and the position **was** stored: `redis-cli GEOPOS drivers:geo d1`.
5. Now POST the same update to **8080**. Terminal A prints the event.

**The limit:** a load balancer sends the driver's POST to any instance, so it is a coin flip whether the right one gets it. The same happens with STOMP, because the simple broker is in-memory too. Stop the second instance when you're done (Ctrl-C in its terminal).

## How this scales to many servers (explained, not built)

```
 Driver app --POST--> Instance B ----PUBLISH "driver:d1" {lat,lng}----> Redis pub/sub
                                                                          |
                                    +-------------------------------------+
                                    | every instance is subscribed        |
                                    v                                     v
                              Instance A                             Instance B
                              (rider d1 is connected here)           (nobody here)
                              forwards to its local SSE/STOMP        ignores it
                              connections
```
How it would work:
- Every instance subscribes to Redis pub/sub channels. Instance B (which got the POST) **publishes** instead of pushing directly.
- Each instance receives every message and forwards it to its **own** local connections (calling the code we already wrote: `pushLocation` or `convertAndSend`). Instances with no matching rider ignore it.
- Our `DriverLocationService` would call `publish(...)` instead of the two push calls, and a Redis listener would call the push code.

Limits of pub/sub (the interview answer):
- **Fire and forget:** if an instance is down or slow at that moment, the message is gone. There's no replay and no storage.
- **At most once** delivery, and **N times the traffic**: every instance gets every message even if it holds no matching rider. Per-driver channels help but cost more subscriptions.
- That's fine for positions (the next one replaces it). For events that must not be lost (trip ended), keep the truth in Postgres and have the client call `GET /trips/{id}` on reconnect. Or use Redis Streams or a real broker that keeps messages.

Other options: **sticky sessions** (the load balancer pins a rider to one instance) don't solve it, because the driver's POST still arrives anywhere. An **external STOMP broker** (RabbitMQ) solves it for STOMP only and adds infrastructure.

## Interview points
- "SSE is one-way over plain HTTP with built-in reconnect. WebSocket is two-way over an upgraded connection. For a rider following a driver, SSE is enough. I'd move to WebSocket when the client also sends frequently, like driver apps getting offers."
- "STOMP is a small text protocol over WebSocket that adds destinations and subscribe. The broker does the fan-out, so I don't write a registry. The cost is that iOS has no built-in client, so you'd use a library or write frames over `URLSessionWebSocketTask`."
- "The simple broker and my SSE registry both live in one JVM's memory. With several instances, the rider is on A and the driver update arrives on B, so nothing reaches the rider. Position state is shared in Redis, but connections aren't."
- "I'd add a Redis pub/sub backplane. Whichever instance gets the update publishes it, and every instance forwards it to its own local connections. It's fire-and-forget with no replay. That's acceptable for positions because the next one replaces it, but not for 'trip ended', so the client re-fetches state from Postgres on reconnect."
- "With the STOMP broker, the driver's request hands the message to a channel and another thread writes to the rider. A slow rider no longer blocks the driver's POST, and Spring cuts off a client that is too slow."

**Likely follow-up:** "When would you choose WebSocket over SSE?"
**Short answer:** When the client sends frequent messages too (chat, driver app receiving offers while sending location), when I need binary data, or when I want one connection for many message types. For a one-way feed through ordinary proxies I'd pick SSE, because it's simpler and reconnects by itself.

**Out-of-scope interview points (not built):**
- Sticky sessions vs a shared broker: sticky sessions keep a client's connection on one server but don't help messages that arrive somewhere else, and they make rolling deploys and rebalancing harder.
- Connection limits: each connection uses a file descriptor and memory, so one node holds tens of thousands at most after tuning (`ulimit -n`, memory, heartbeats). Capacity planning is "connections per node".
- WebSocket authentication: browsers can't set headers on a WebSocket, so a token goes in the query string or the first message, and a handshake interceptor validates it. Then you check at subscribe time that this user may see this topic.

## Check questions (answer in your own words)
1. Why does a rider connected to server A get nothing when the driver's update is handled by server B, and what is the shape of the fix with Redis pub/sub?
2. Give two situations in this app where you would pick WebSocket over SSE, and one where SSE is still the better choice.

I won't give the answers until you reply.

## Do-not-forget
- **Both channels stay on:** `DriverLocationService` now calls SSE and STOMP in a row. If we kept both for real, we'd put them behind one interface. We don't, because both are demonstration code.
- **`trip-ended` is not sent over STOMP.** Only location is. SSE still does both.
- **Guessable topics:** `/topic/drivers/driver-1/location` can be subscribed by anyone. SSE's trip UUID was a harder-to-guess handle.
- **The Redis backplane is not built.** It goes in the README under "what I'd change at 100× traffic".
- **Checkpoint 8** comes back to slow consumers, the send limits mentioned above, and rate-limiting driver updates.
- **Still open from earlier:** the checkpoint 5 and 6 predictions and check questions, and the checkpoint 9 test clean-up (shared helper, base class rename).