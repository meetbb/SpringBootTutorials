# Checkpoint 7, Part 2: Brokers (simple broker, "lives in the JVM", RabbitMQ)

**Read Part 1 first** (`Checkpoint7_Part1_WebSocket_STOMP_Interceptor.md`). Part 3 covers scaling.

**What you'll be able to say after this file:**
- What a broker is, and what the simple broker does (and doesn't).
- What "it lives in the JVM" means, with a picture you can draw in an interview.
- What RabbitMQ is, what problems it solves, and when to choose it (and when not to).

---

## Mini-dictionary

| Word | Plain meaning |
|---|---|
| **Process** | One running program on a computer. Your Spring app, when started, is one process. |
| **JVM** | **J**ava **V**irtual **M**achine: the process that runs your Java program. "The JVM" and "your running app" are the same thing in this file. |
| **Heap / memory** | The JVM's private working memory. Your objects, maps and lists live there. **No other process can see it.** |
| **Instance** | One running copy of your app. Start the app twice on two ports and you have two instances. |
| **Broker** | A middleman that receives messages and delivers them to whoever should get them. |
| **Producer / Publisher** | Whoever sends a message. |
| **Consumer / Subscriber** | Whoever receives it. |
| **Queue** | A line of waiting messages. Messages leave in order, and each is usually handled by one consumer. |
| **Exchange** | (RabbitMQ) The sorting desk that decides which queue(s) get a new message. |
| **Ack (acknowledge)** | The consumer telling the broker "I finished this message, you can delete it". |
| **Durable / persistent** | Survives a restart because it was written to disk. |
| **Throughput** | How many messages per second something can handle. |

---

## 3. What is the simple broker, and what does "it lives in the JVM" mean?

### The broker's job, in one picture
A **broker** is a post office. Senders drop a message at a mailbox address; the post office looks up who is signed up for that address and delivers a copy to each.

```
   Publisher                      Broker                         Subscribers
 (our driver service)       (the post office)                 (riders' phones)

  "d1 moved to 12.98"  --->  looks up the                 --->  Rider A  gets it
   address:                  address in its                --->  Rider B  gets it
   /topic/drivers/d1/        sign-up table
   location
```

### The simple broker is a HashMap, basically
When we wrote `registry.enableSimpleBroker("/topic")`, Spring created an object inside our app that keeps a table:

```
   destination                                  ->   who subscribed
   -----------------------------------------------------------------------
   /topic/drivers/d1/location                   ->   [ session-17 ]
   /topic/drivers/d2/location                   ->   [ session-3, session-9 ]
```
- A `SUBSCRIBE` frame adds a row entry.
- Publishing to a destination = look up the row, write the message into each session's WebSocket.
- A disconnect removes the session from the table.

There is no separate program, no database, no network hop. It's ordinary Java objects in your app, a plain data structure.

### "It lives in the JVM": what that actually means

**Your running app is one process, and every process has its own private memory.** The table above is an object in that memory.

```
  COMPUTER / SERVER 1                              COMPUTER / SERVER 2
 +--------------------------------------+        +--------------------------------------+
 |  Instance A  (one JVM process)       |        |  Instance B  (another JVM process)   |
 |                                      |        |                                      |
 |  +--------------------------------+  |        |  +--------------------------------+  |
 |  | simple broker table (memory)   |  |        |  | simple broker table (memory)   |  |
 |  | /topic/drivers/d1/location ->  |  |        |  | (empty: nobody connected here) |  |
 |  |   [ rider-1's session ]        |  |        |  |                                |  |
 |  +--------------------------------+  |        |  +--------------------------------+  |
 |                                      |        |                                      |
 |  rider-1's WebSocket is open HERE    |        |                                      |
 +--------------------------------------+        +--------------------------------------+
                 ^                                                 ^
                 |            NO connection between the           |
                 +------------ two memories. They cannot ----------+
                               see each other's tables.
```

What follows from that:

| Fact | Consequence |
|---|---|
| The table exists only in the memory of the process that holds the connections. | A message published on instance **B** finds an **empty table** and goes nowhere. Rider-1 sits on A. |
| Memory belongs to the process. | **Restart the app** and the table is gone, and every WebSocket drops. Clients must reconnect and re-subscribe. |
| Memory is limited. | Thousands of connections is fine. Millions is not. |
| Nothing is stored. | A message with no subscriber is **dropped**. Nobody keeps it. |

> **iOS analogy.** A Swift dictionary inside one running app. Another user's phone running the same app has its own separate dictionary. Changing yours doesn't change theirs. To share, you'd need something outside both apps (a server, iCloud). The same here: to share across instances, we need something outside the JVMs. That's Part 3.

### When is the simple broker fine?
- One instance (local development, a small app, our project right now).
- Messages that are disposable (a position that gets replaced a second later).
- You want zero extra infrastructure.

### When is it NOT enough?
- Several instances (the problem above).
- You need messages to survive restarts or be replayed.
- You need delivery guarantees.

### Say it out loud
> "The simple broker is an in-memory table of destination to subscribed sessions, living inside my app's JVM. It's the fastest and simplest option. But the table is private to that process: a second instance has its own empty table, and a restart wipes it. So it only works with a single instance."

---

## 4. What is RabbitMQ?

### One sentence
**RabbitMQ is a separate server program (a message broker) that receives messages from producers, stores them safely in queues, and delivers them to consumers, even if the consumers are slow, busy or restarting.**

> **Analogy.** A real post office with a sorting room. Senders don't need the recipient to be home. Letters wait in a pigeonhole until the recipient picks them up. If the recipient is out, the letter stays there.

### The pieces, in a picture

```
 PRODUCERS            RABBITMQ SERVER (its own process, its own machine)            CONSUMERS
                  +----------------------------------------------------------+
 Trip service --->|  EXCHANGE      "sorting desk": decides which queue(s)    |
  "trip done"     |   |            get this message (using routing rules)    |
                  |   |                                                      |
                  |   +--> [ queue: send-receipt ]  ===> Email worker 1      |
                  |   |                              ===> Email worker 2     |
                  |   +--> [ queue: analytics    ]  ===> Analytics service   |
                  |   +--> [ queue: notify-rider ]  ===> Notification svc    |
                  +----------------------------------------------------------+
```
Read it left to right:
1. The producer sends **one** message to an **exchange**.
2. The exchange follows **bindings** (rules) and copies the message into the matching **queues**.
3. Each queue holds messages until a **consumer** takes one.
4. When the consumer finishes, it sends an **ack** and RabbitMQ deletes the message. If the consumer crashes before acking, RabbitMQ gives the message to another consumer.

Two exchange kinds worth knowing:
- **fanout:** copy to *all* bound queues (broadcast).
- **topic:** copy to queues whose pattern matches (like `trip.completed.*`).

### Competing consumers: how work gets shared
```
                         +--> Worker 1  (takes message 1, 3, 5)
  [ queue: send-receipt ]|
                         +--> Worker 2  (takes message 2, 4, 6)
```
Add a worker and the work spreads over three. Remove one and the other picks up the slack. The producer never changes.

### What problems does it solve?

| Problem | How RabbitMQ helps |
|---|---|
| **The producer shouldn't wait.** Sending a receipt email takes 2 s, but the rider's "complete trip" call shouldn't. | The producer drops a message in the queue (milliseconds) and moves on. A worker sends the email later. |
| **Traffic spikes.** 10,000 trips complete at 6 pm. | The queue absorbs the burst. Workers drain it at their own speed. The system doesn't fall over. |
| **A consumer is down.** The email service restarted. | Messages wait in the queue. Nothing is lost (if the queue is durable). |
| **Failures and retries.** A message fails to process. | No ack means redelivery. After too many failures it goes to a **dead-letter queue** for inspection. |
| **Many services need the same news.** | One publish, many queues, each service has its own copy. |
| **Services shouldn't know each other.** | The trip service doesn't call the email service. It only knows the exchange. |

### When is RabbitMQ the best choice?
- **Background jobs / task queues:** emails, PDFs, image processing, webhooks.
- **Reliable delivery between services:** "trip completed" must reach billing, even if billing is down for 10 minutes.
- **Smart routing:** different messages to different consumers by rules.
- **Work spread over many workers** with retries and a dead-letter queue.

### When is it NOT the best choice?
| Need | Better tool | Why |
|---|---|---|
| Disposable live updates (our driver position) | **Redis pub/sub** | We already run Redis. Nothing needs to be stored. |
| A huge, replayable event history (millions per second, rewind to yesterday) | **Kafka** | Kafka keeps an ordered log you can re-read. RabbitMQ deletes messages once acked. |
| A small single-instance app | **Nothing / simple broker** | One more server to run, monitor and pay for. |

### Quick comparison

| | Simple broker | Redis pub/sub | RabbitMQ | Kafka |
|---|---|---|---|---|
| Where it runs | inside your JVM | inside Redis | own server | own cluster |
| Stores messages? | no | no | yes (queues) | yes (a log) |
| Survives a restart? | no | no (the message is gone) | yes (if durable) | yes |
| Delivery guarantee | none | at most once | at least once (with acks) | at least once, replayable |
| Multi-instance | no | yes | yes | yes |
| Extra infrastructure | none | none (we have Redis) | yes | yes (most) |
| Our use | now | the scaling fix we explain | not used | not used |

### How RabbitMQ connects to our STOMP setup
RabbitMQ has a **STOMP plugin**: it can speak STOMP itself. Spring then lets you swap the simple broker for it:

```java
registry.enableStompBrokerRelay("/topic")    // instead of enableSimpleBroker
        .setRelayHost("rabbitmq-host")
        .setRelayPort(61613);                // RabbitMQ's STOMP port
```
"Relay" means: our app no longer keeps the table. It forwards (relays) subscribe and publish frames to RabbitMQ, which keeps the table for **all** instances.

```
   Rider (on Instance A)                                            Driver POST (lands on Instance B)
        |                                                                      |
        | SUBSCRIBE                                                            | convertAndSend
        v                                                                      v
   +------------+    relay    +-----------------+    relay            +------------+
   | Instance A | ----------> |    RabbitMQ     | <------------------ | Instance B |
   +------------+             |  (ONE shared    |                     +------------+
        ^                     |  sub. table)    |
        |        MESSAGE      |                 |
        +---------------------+-----------------+
```
Since the table is in **one** shared place, the message published by B reaches the rider on A.

**Why we don't use it here:** it adds a whole server, and we already have Redis. For disposable positions, Redis pub/sub is enough (Part 3).

### Say it out loud
> "RabbitMQ is a standalone message broker. Producers publish to an exchange, which routes copies into queues, and consumers take messages and acknowledge them. It decouples services, absorbs spikes, retries failures, and spreads work over many workers. I'd pick it for reliable background work and service-to-service events. For disposable live positions I'd use Redis pub/sub, and for a replayable history I'd use Kafka."

---

## Self-check
1. In one sentence, what is the "table" inside the simple broker, and where does it live?
2. Instance A holds the rider's WebSocket and instance B gets the driver's POST. Why does the message go nowhere with the simple broker?
3. Name two problems a queue (RabbitMQ) solves that a plain HTTP call between services does not.
4. Which would you pick for each: (a) sending a receipt email after a trip, (b) driver positions to riders, (c) a replayable log of every trip event?

**Next:** `Checkpoint7_Part3_Scaling_To_Many_Servers.md`
