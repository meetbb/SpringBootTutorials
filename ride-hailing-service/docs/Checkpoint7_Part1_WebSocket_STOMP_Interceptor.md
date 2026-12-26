# Checkpoint 7, Part 1: The wire (WebSocket, STOMP, ChannelInterceptor)

**Read this first.** Part 2 covers brokers (simple broker, RabbitMQ). Part 3 covers scaling to many servers.

**What you'll be able to say after this file:**
- What a WebSocket is, and why a "raw" one is not enough for a real app.
- What STOMP adds, and what a STOMP conversation looks like frame by frame.
- What a `ChannelInterceptor` is, and why we'd want one.

---

## Mini-dictionary (every word used below)

| Word | Plain meaning |
|---|---|
| **TCP connection** | A reliable pipe between two computers. Bytes go in one end and come out the other, in order. Everything here (HTTP, WebSocket) rides on top of it. |
| **HTTP request/response** | The client asks, the server answers, done. The server can never speak first. |
| **Protocol** | An agreed set of rules for a conversation ("say X, then I answer Y"). |
| **Handshake** | The first exchange where both sides agree on the rules before the real conversation starts. |
| **Full-duplex** | Both sides can talk at the same time, at any moment, like a phone call. |
| **Frame** | One packet of a protocol: a small, self-contained message with a known start and end. |
| **Header** | A "label: value" line that describes the message (who it's for, what type it is). |
| **Destination** | An address string like `/topic/drivers/d1/location`. It says where a message goes. |
| **Middleware / interceptor** | Code that sits in the path of every message and can look at it, change it, or stop it. |

---

## 1. What is a "raw" WebSocket?

### The problem it solves
Normal HTTP is **ask, then answer**. The server can never speak first.
To show a moving car, the app would have to keep asking "where is it now?".

### Three ways to talk, drawn as timelines

```
HTTP (letters)              SSE (one-way pipe)           WebSocket (phone call)
 Client     Server           Client     Server            Client     Server
   |--ask---->|                |--ask---->|                 |--hello-->|
   |<-answer--|                |<--data---|                 |<-hello---|
   |--ask---->|                |<--data---|                 |--msg---->|
   |<-answer--|                |<--data---|                 |<--msg----|
   |--ask---->|                |<--data---|                 |<--msg----|
   |<-answer--|                |   ...    |                 |--msg---->|
 Server only talks           Server talks anytime.         EITHER side talks anytime.
 when asked.                 Client only listens.
```

### How a WebSocket starts: it begins as a normal HTTP request
The client sends an ordinary HTTP request that says "I'd like to upgrade this connection":

```
GET /ws HTTP/1.1
Host: localhost:8080
Upgrade: websocket              <- "please switch protocols"
Connection: Upgrade
Sec-WebSocket-Key: SGVsbG8sIHdvcmxkIQ==   <- random value, used for a safety check
Sec-WebSocket-Version: 13
```
The server answers:
```
HTTP/1.1 101 Switching Protocols     <- 101 means "OK, we are not doing HTTP any more"
Upgrade: websocket
Connection: Upgrade
Sec-WebSocket-Accept: ...            <- computed from the key above
```
From that moment, **the same TCP connection stays open** and stops speaking HTTP. Both sides now send small **frames**.

That's what your `curl` handshake check in the checkpoint steps does: it asks for the upgrade and you see `101`.

### What travels after the handshake
```
+----------+----------------------------------------+
| frame    | what it is                             |
+----------+----------------------------------------+
| text     | a string (usually JSON)                |
| binary   | raw bytes (images, protobuf)           |
| ping/pong| "are you still there?" / "yes"         |
| close    | "I'm hanging up"                       |
+----------+----------------------------------------+
```
Frames keep message boundaries. If the server sends 3 messages, the client receives exactly 3, not one blob of bytes.

### What "raw" means: you only get a pipe
A raw WebSocket gives you a **pipe that carries messages**. It has **no idea** about:
- topics ("I only want driver d1"),
- subscribing or unsubscribing,
- message types ("this is a location, that is an error"),
- who should receive what.

You must invent all of that yourself. Here is a real raw WebSocket server, to show how much you'd write:

```java
// Standalone: the "registry" you must build and maintain yourself
@Component
class LocationHandler extends TextWebSocketHandler {
    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();

    @Override public void afterConnectionEstablished(WebSocketSession s) { sessions.add(s); }
    @Override public void afterConnectionClosed(WebSocketSession s, CloseStatus st) { sessions.remove(s); }

    // And now: which driver does each session care about? You must invent a message format
    // like {"type":"subscribe","driver":"d1"}, parse it, and store session -> driver yourself.
    void broadcast(String json) throws IOException {
        for (WebSocketSession s : sessions) s.sendMessage(new TextMessage(json)); // everyone gets everything
    }
}
```
This is what we built by hand with `TripStreamRegistry` for SSE.

### iOS comparison
```swift
let task = URLSession.shared.webSocketTask(with: URL(string: "ws://localhost:8080/ws")!)
task.resume()
task.send(.string("hello")) { _ in }           // you can send
task.receive { result in /* and receive */ }   // at any moment: that's full-duplex
```
It's the same raw pipe. iOS gives you the pipe, not the "topics" on top of it.

### Say it out loud
> "A WebSocket starts as an HTTP request that is upgraded with a `101`. After that, the same TCP connection stays open and both sides can send small frames at any time. It's a raw pipe: no topics, no subscribe, no message types. I'd have to build those myself."

---

## 2. What is STOMP and how does it work?

### The problem STOMP solves
A raw WebSocket is like a **phone line**. Both sides can talk, but nobody has agreed on what to say.
**STOMP** (Simple Text Oriented Messaging Protocol) is an **agreed script** that rides on the WebSocket:

```
   Your app code        ("send this position to driver d1's topic")
        |
   STOMP                (the agreed language: SUBSCRIBE, SEND, MESSAGE...)
        |
   WebSocket            (the pipe that carries it)
        |
   TCP                  (the reliable wire)
```

> **Analogy.** A WebSocket is a postal road. STOMP is the post office rules: forms to fill (frames), a mailbox address on every envelope (the destination), and a way to say "deliver everything addressed to this mailbox to me" (subscribe).

### What a STOMP frame looks like
A frame is plain text with a fixed shape:

```
COMMAND                      <- what this frame is doing
header1:value1               <- labels
header2:value2
                             <- one blank line
body goes here^@             <- ^@ is the "null byte" that ends the frame
```

### The commands you need to know

| Command | Who sends it | Meaning |
|---|---|---|
| `CONNECT` / `CONNECTED` | client / server | open the STOMP session |
| `SUBSCRIBE` | client | "send me everything for this destination" |
| `UNSUBSCRIBE` | client | "stop sending me that" |
| `SEND` | client | "deliver this message to a destination" |
| `MESSAGE` | server | "here's a message from a destination you subscribed to" |
| `RECEIPT` | server | "I got your frame" (only if the client asked) |
| `ERROR` | server | "something went wrong", then the connection closes |
| `DISCONNECT` | client | "I'm leaving" |

### A full conversation in our app

```
   Rider's app                                          Server (our Spring app)
        |                                                         |
        |==== HTTP upgrade request (Upgrade: websocket) ========>|
        |<=== 101 Switching Protocols ============================|   <- WebSocket is open
        |                                                         |
        |--- CONNECT ------------------------------------------->|   <- "start a STOMP session"
        |<-- CONNECTED -------------------------------------------|
        |                                                         |
        |--- SUBSCRIBE                                           |
        |      destination:/topic/drivers/d1/location ----------->|   <- "I care about driver d1"
        |                                                         |
        |            (time passes...)                             |
        |                                                         |
        |        a driver POSTs a new location; our service       |
        |        calls messagingTemplate.convertAndSend(...)      |
        |                                                         |
        |<-- MESSAGE                                              |
        |      destination:/topic/drivers/d1/location             |
        |      {"lat":12.98,"lng":77.6} --------------------------|   <- pushed, no request needed
        |<-- MESSAGE (next position) ------------------------------|
        |                                                         |
        |--- DISCONNECT ------------------------------------------>|
```

### What is a "destination"?
Just a **string** that works like a mailbox address. Nothing is created in advance. The first subscriber or publisher brings it to life.

Two conventions you'll hear:
- **`/topic/...`**: one message goes to **everyone** who subscribed (broadcast). Our location feed uses this.
- **`/queue/...`**: one message goes to **one** consumer (work being shared out, or a private message to one user).

The broker (Part 2) decides what these prefixes mean. In our config, `enableSimpleBroker("/topic")` says "destinations starting with `/topic` are handled by the broker".

### What our Spring code does for you
You never write frames by hand.

```java
messagingTemplate.convertAndSend("/topic/drivers/d1/location", new DriverLocationEvent(12.98, 77.6));
//                                 ^ destination                  ^ Java object, turned into JSON for the frame body
```
Spring turns that into a `MESSAGE` frame and sends it to every session subscribed to that destination.

(Spring also supports client-to-server `SEND` frames handled by `@MessageMapping` methods under an `/app` prefix. We **don't use that**. Our server only pushes. Mentioning it is enough.)

### Raw WebSocket vs STOMP

| | Raw WebSocket | STOMP over WebSocket |
|---|---|---|
| What you get | a pipe | a pipe + subscribe + destinations |
| Who tracks "who wants what" | **you** (a registry like our SSE one) | the broker |
| Message types / headers | you invent them | built in |
| Client libraries | `URLSessionWebSocketTask` is enough | iOS has no built-in STOMP client: use a library or write the frames |
| Overhead | lowest | a bit more text per message |
| Best when | simple custom protocol, binary data, max control | you want topics and fan-out without writing them |

### iOS honesty box
On iOS you would open `URLSessionWebSocketTask`, send the text `CONNECT\naccept-version:1.2\n\n\0`, then `SUBSCRIBE\nid:sub-0\ndestination:/topic/drivers/d1/location\n\n\0`, and parse incoming `MESSAGE` frames. Libraries exist for this, but that is extra code. It's the real cost of STOMP on iOS, and the honest interview answer is: "STOMP is a convenience, not a necessity."

### Say it out loud
> "STOMP is a small text protocol that runs on top of a WebSocket. It adds destinations and subscribe, so a client says 'I want `/topic/drivers/d1/location`' once, and the broker pushes every matching message. The client sends a SUBSCRIBE frame and receives MESSAGE frames. I don't write a registry because the broker keeps it."

---

## 3. What is a `ChannelInterceptor`?

### First: how a message travels inside Spring
Spring doesn't hand messages directly from one place to another. It moves them through **channels** (think of them as conveyor belts):

```
 clients' frames                                                       frames to clients
 (SUBSCRIBE, SEND)                                                     (MESSAGE)
        |                                                                   ^
        v                                                                   |
 +---------------------+     +-------------------------+     +----------------------+
 | clientInboundChannel| --> |       the broker        | --> | clientOutboundChannel|
 |  "from the clients" |     | (keeps subscriptions,   |     |   "to the clients"   |
 +---------------------+     |  picks recipients)      |     +----------------------+
                             +-------------------------+
                                       ^
                                       |  our convertAndSend(...) enters here
                              (brokerChannel)
```
Reading it: a `SUBSCRIBE` from the rider comes in through the **inbound** belt and the broker records it. When our `DriverLocationService` calls `convertAndSend`, the message goes to the broker, which finds the subscribers and puts a `MESSAGE` on the **outbound** belt toward their sockets.

### The interceptor is a security checkpoint on a belt

> **Analogy.** Airport security. Every bag on the belt passes the checkpoint. The officer can wave it through, change it, or pull it off the belt.

A `ChannelInterceptor` is code you attach to a belt. Spring calls it for every message **before** it moves on (`preSend`). It can:
- **let it through** (return the message),
- **change it** (return a modified message),
- **block it** (throw an exception or return `null`).

If you know web development: it's like a Servlet **Filter**, but for messages. On iOS, it's like a `URLProtocol` subclass or a middleware layer that sees every request.

### A tiny example (not our project)
```java
// Standalone: refuse any SUBSCRIBE to a destination the user may not see
class SubscribeGuard implements ChannelInterceptor {

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor frame = StompHeaderAccessor.wrap(message);   // lets us read STOMP headers
        if (StompCommand.SUBSCRIBE.equals(frame.getCommand())) {
            String destination = frame.getDestination();                 // e.g. /topic/drivers/d1/location
            if (!userMaySee(destination)) {
                throw new MessagingException("Not allowed to subscribe to " + destination); // blocks it
            }
        }
        return message;   // everything else passes through unchanged
    }
}

// You attach it in the same config class where you enabled STOMP:
//   public void configureClientInboundChannel(ChannelRegistration registration) {
//       registration.interceptors(new SubscribeGuard());
//   }
```

### Why I mentioned it for OUR project
Remember the security step backwards? Our topic is `/topic/drivers/driver-1/location`, and `driver-1` is guessable. **Anyone** can subscribe.

With SSE, the rider's URL contained the trip's random UUID, which acts like a secret ticket.

A `ChannelInterceptor` on `SUBSCRIBE` is the place to check: "Does this person own a trip whose driver is `driver-1`?" If not, block it.

We **don't build it** (authentication is out of scope, and we'd need to know who the user is first), but you can say:

> "The simple fix is an interceptor on the inbound channel that checks every SUBSCRIBE against the user's active trip, and rejects destinations they don't own."

### Methods you may see
| Method | When it runs |
|---|---|
| `preSend` | before the message is put on the channel (can modify or block) |
| `postSend` | right after it was sent |
| `afterSendCompletion` | after everything finished, even if it failed (for clean-up) |

### Say it out loud
> "Spring moves WebSocket messages through channels. A `ChannelInterceptor` sits on a channel and sees every message first, so it can allow, change or reject it. I'd attach one to the inbound channel to authorize SUBSCRIBE frames, because my topics are keyed by guessable driver ids."

---

## Self-check (try to answer aloud before moving on)
1. What does the `101` response mean, and what stays the same afterwards?
2. Name two things a raw WebSocket doesn't give you that STOMP does.
3. Draw (or describe) the path of one `convertAndSend` call through the three channels.
4. What would a `ChannelInterceptor` check in our app, and on which STOMP command?

**Next:** `Checkpoint7_Part2_Brokers_SimpleBroker_RabbitMQ.md`
