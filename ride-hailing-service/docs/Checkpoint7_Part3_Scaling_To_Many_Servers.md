# Checkpoint 7, Part 3: Scaling live updates to many servers

**Read Parts 1 and 2 first.**

This is told as a story in 8 small steps. Each step adds one idea and one picture. Stop after any step and you still know something complete.

**What you'll be able to do after this file:** draw the problem and the fix on a whiteboard, and give a 30-second interview answer.

---

## Mini-dictionary

| Word | Plain meaning |
|---|---|
| **Instance** | One running copy of your app (one JVM process). |
| **Load balancer** | A traffic cop in front of the instances. It receives every request and hands it to one instance. |
| **Round robin** | A balancer rule: "next request goes to the next instance in the list": A, B, C, A, B, C... |
| **Shared state** | Data **every** instance can see because it lives outside them (Redis, Postgres). |
| **Private state** | Data that exists only in **one** instance's memory (open connections, the simple broker table). |
| **Sticky session** | A balancer rule: "this client always goes to the same instance". |
| **Pub/sub** | Publish/subscribe: one side **publishes** to a named channel, and everyone **subscribed** to it gets a copy. |
| **Backplane** | A shared message channel that connects all instances so they can pass news to each other. |
| **Fan-out** | One message being copied to many receivers. |
| **At-most-once** | Delivered once or not at all (never twice, but it may be lost). |

---

## Step 1: One server. Everything works.

```
   Driver app --POST location-->  +---------------------------+  --MESSAGE-->  Rider app
                                  |   ONE instance             |
                                  |                            |
                                  |   Redis GEO  (position)    |
                                  |   in-memory table:         |
                                  |    d1 -> rider's connection|
                                  +---------------------------+
```
The driver's POST and the rider's open connection land on the **same** process. The code looks up "who watches d1?" in local memory and finds the rider. This is where we are now.

---

## Step 2: Why would we ever run more than one server?

| Reason | Meaning |
|---|---|
| **Capacity** | One JVM can only hold so many open connections and handle so many requests. |
| **Availability** | If the only server crashes, the whole product is down. With three, two keep running. |
| **Deploys** | You can restart them one at a time with no downtime. |

So production looks like this, with a **load balancer** in front:

```
                           +--> Instance A
   Everyone's requests --> LB --> Instance B     <- the balancer picks one for EACH request
                           +--> Instance C
```

---

## Step 3: The problem. Two kinds of data.

Every instance can reach **shared state** (Redis and Postgres sit outside them). But some data is **private** to one instance.

```
                 +---------------------- SHARED (everyone sees it) ----------------------+
                 |    Redis: drivers:geo, drivers:busy        Postgres: trip table       |
                 +----------------^----------------------------------^-------------------+
                                  |                                  |
         +------------------------+----------------+   +-------------+-------------------+
         |   Instance A                            |   |   Instance B                    |
         |   PRIVATE memory:                       |   |   PRIVATE memory:               |
         |   d1 -> rider-1's open connection       |   |   (empty: no riders connected)  |
         +-----------------------------------------+   +---------------------------------+
                    ^                                                ^
                    | open connection (hours)                        | driver's POST (milliseconds)
                    |                                                |
               Rider-1's phone                                  Driver d1's phone
```

**Walk through what happens:**
1. Rider-1 opened the stream. The balancer sent that connection to **A**. It stays open. A remembers it **in its own memory**.
2. Driver d1's phone sends `POST /drivers/d1/location`. That is a separate request. The balancer picks **B** this time (round robin).
3. B saves the position to Redis (shared, fine). Then it asks its **own** memory: "who's watching d1?" **Nobody.** B's table is empty.
4. The update is lost for the rider. No error, no log, the car just doesn't move on the rider's screen.

> The cruel part: it works perfectly on your laptop (one instance) and fails only in production (several). That's why interviewers love this question.

---

## Step 4: "Why not make the same instance serve both?" (sticky sessions)

A natural idea: tell the balancer "always send this client to the same instance" (**sticky session**).

It doesn't help, because the two clients are **different people on different phones**:

```
   Rider-1's phone  --sticky-->  Instance A
   Driver d1's phone --sticky--> Instance B      <- sticky only means "the SAME client returns to the SAME instance"
```
The balancer has no way to know "d1's POSTs must go wherever rider-1 happens to be". It would need to parse the request, look up trips, and route by trip. That's possible but heavy, and a trip's rider and driver would all need to be pinned to one instance, leaving the load unbalanced. So we don't route around the problem. We **connect the instances to each other**.

---

## Step 5: The idea. A shared "radio channel".

> **Analogy.** A radio station. The driver's instance doesn't need to know **where** the rider is. It just **broadcasts** on a channel. Every instance has its radio **tuned in**. The one holding the rider hears it and acts. The others hear it and ignore it.

This is **Redis pub/sub**. Redis, which we already run, has two commands:

```
   SUBSCRIBE driver:d1:location       <- "tune my radio to this channel"
   PUBLISH   driver:d1:location "..." <- "broadcast on this channel"
```
You can try it right now with two terminals on your machine:
```
 Terminal 1:  redis-cli SUBSCRIBE news            (it waits)
 Terminal 2:  redis-cli PUBLISH news "hello"      (Terminal 1 prints "hello")
```
And the important detail: **Redis does not store the message.** It pushes it to whoever is subscribed *at that instant* and forgets it. If your radio is off, you miss the song.

---

## Step 6: The full flow, numbered

```
 (1) Driver d1's phone
        |   POST /drivers/d1/location
        v
 (2) Load balancer picks Instance B
        |
        v
 +----------------+  (3) write position        +--------------------+
 |  Instance B    | -------------------------> |   Redis GEO (state)|
 |                |                            +--------------------+
 |                |  (4) PUBLISH "d1 moved"    +--------------------+
 |                | -------------------------> |  Redis pub/sub     |
 +----------------+                            +---------+----------+
                                                         |
                    (5) Redis copies it to EVERY instance that subscribed
                      +----------------------------------+----------------------+
                      v                                  v                      v
               +-------------+                    +-------------+        +-------------+
               | Instance A  |                    | Instance B  |        | Instance C  |
               | (6) checks  |                    | checks its  |        | checks its  |
               | its OWN     |                    | own table:  |        | own table:  |
               | table:      |                    | nobody for  |        | nobody for  |
               | rider-1 !!  |                    | d1 -> drop  |        | d1 -> drop  |
               +------+------+                    +-------------+        +-------------+
                      |
                      | (7) writes SSE event / STOMP MESSAGE to rider-1's open connection
                      v
               Rider-1's phone: the car moves
```

**What changed in our code (the shape, not a recipe):**
- `DriverLocationService` stops calling `tripStreams.pushLocation(...)` and `stompPublisher.publish(...)` directly. It **publishes to Redis** instead.
- Each instance has a small **listener** that receives every Redis message and calls the same push code we already wrote.
- Nothing else changes: the registry, the broker and the endpoints stay.

Pseudo-code (to see the shape, **not to type in**):
```java
// On the instance that received the driver's POST:
redis.convertAndSend("driver:d1:location", "{\"lat\":12.98,\"lng\":77.6}");   // PUBLISH

// On EVERY instance, once at startup:
onRedisMessage(channel, json) {
    String driverId = driverIdFrom(channel);
    tripStreams.pushLocation(driverId, ...);     // looks in THIS instance's private table
    stompPublisher.publish(driverId, ...);       // nobody here? the call is a cheap no-op
}
```

> **Why this is clever:** the instance that gets the POST never needs to know which instance holds the rider. Redis is the shared meeting place.

---

## Step 7: The costs. Be ready to name them.

### Cost 1: everybody hears everything (fan-out waste)
```
   10,000 driver updates per second, 3 instances
   -> EVERY instance receives all 10,000 messages per second,
      even though each holds only about a third of the riders
      and most drivers have no rider watching at all.
```
**Mitigation:** do not use one big channel. Use a **channel per driver**, and have an instance **subscribe to `driver:d1:location` only while a local rider watches d1**, and unsubscribe when the last one leaves. Now instances receive only the traffic they need.

### Cost 2: messages are not stored (at-most-once)
The timeline when Instance A restarts for 2 seconds:

```
 time ->   0s        1s        2s        3s        4s
 A:        up        DOWN      DOWN      up again  up
 Updates:  m1 -----> m2 ------ m3 ------ m4 -----> m5
 Rider-1:  got m1    missed m2 missed m3  (also lost its connection and must reconnect)
```
Messages m2 and m3 are **gone**. Redis pub/sub keeps nothing. For positions that's acceptable: **the next position replaces the lost one** within a second.

For something that must not be lost (**"trip ended"**), pub/sub alone is not safe. The fix is: **Postgres is the truth.** When the rider's app reconnects, it first calls `GET /trips/{id}` (the real state) and then reopens the stream.

| Message type | Lost message impact | Strategy |
|---|---|---|
| Driver position | tiny: replaced soon | pub/sub is fine |
| Trip ended / driver arrived | big: rider never learns | state in Postgres + client re-fetches on reconnect (or a durable queue/stream) |

### Cost 3: it's one more moving part
Pub/sub rides on the same Redis, so no new server, but Redis is now in the path of every live update. If Redis is down, live updates are down. That's one reason a very large system shards Redis by city (an out-of-scope bullet for checkpoint 3).

---

## Step 8: All the options side by side

| Option | Idea | Fixes multi-instance? | Verdict for us |
|---|---|---|---|
| **Sticky sessions** | pin each client to one instance | **No.** The driver and the rider are different clients. | skip |
| **Redis pub/sub backplane** | all instances share a "radio channel" | **Yes** | **best fit**: we already run Redis, positions are disposable |
| **External STOMP broker (RabbitMQ relay)** | one shared broker holds all subscriptions | Yes, for STOMP | heavier: a new server, and SSE would still need its own fix |
| **Kafka / Redis Streams** | a stored log that instances read from | Yes, and **replayable** | worth it when you need history or guaranteed delivery |
| **One giant instance** | no second server, no problem | n/a | no redundancy; a single point of failure |

---

## Your 30-second interview answer (say it aloud 3 times)

> "With one instance, the driver's update and the rider's open connection are in the same process, so I find the connection in memory and write to it. With several instances, the rider's connection lives in A's memory, but the driver's POST can land on B, and B's table is empty. Position data is shared in Redis, but open connections are private to each instance. Sticky sessions don't help, because the driver and the rider are different clients. So I add a **backplane**: the instance that gets the POST publishes the update to Redis pub/sub, every instance listens and forwards it to its own local connections, and the ones with no matching rider ignore it. The trade-offs are that every instance sees all messages, which I reduce with per-driver channels subscribed only while someone is watching, and that pub/sub is fire-and-forget. That's fine for positions, but for 'trip ended' I'd keep the state in Postgres and have the client re-fetch it on reconnect."

### The follow-up you'll probably get
**"What if Redis pub/sub drops a message?"**
> "For positions I don't care: the next one is a second away. For critical events I don't rely on pub/sub alone. The truth is in Postgres, the client re-fetches state on reconnect, or I use Redis Streams or a real broker that keeps messages."

---

## One-page cheat sheet (the mind map)

```
                       LIVE UPDATES AT SCALE
                               |
        +----------------------+-----------------------+
        |                      |                       |
   ONE INSTANCE           MANY INSTANCES           THE FIX
   memory table           connection is on A,      Redis pub/sub "radio channel"
   finds the rider        POST lands on B          B publishes -> all instances hear
        |                      |                       -> the owner of the connection sends
     works                 table empty                   -> others ignore
                           -> update lost
                               |
                     sticky sessions? NO
                     (driver and rider are
                      different clients)

   COSTS:  everyone hears everything -> per-driver channels, subscribe only when needed
           at-most-once               -> positions OK; "trip ended" -> Postgres + refetch
```

---

## Self-check
1. Name one thing that is **shared state** and one that is **private state** in our app.
2. Walk through why the rider sees nothing when the POST lands on B. What exactly is empty?
3. Why don't sticky sessions fix it?
4. What does Redis do with a published message when nobody is subscribed?
5. Give one message type where losing it is fine and one where it isn't, and what you'd do differently.

**When you've read all three parts, tell me which ones still feel fuzzy, and we'll start the Checkpoint 7 steps.**
