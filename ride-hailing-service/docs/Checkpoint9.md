# Checkpoint 9: Slow SSE consumers ("latest wins") + why UDP (explained only)

**One sentence:** a slow rider's phone must never slow the driver's request, so the driver's thread only drops the newest position into a slot, and a separate sender thread writes it.

---

## The problem (from checkpoint 6)

```
BEFORE: the driver's own request thread writes to the rider's socket

 Driver POST --> [request thread] --> Redis writes --> emitter.send(...) ---> rider's socket
                                                          ^
                                          rider on bad signal: the write BLOCKS
                                          so the DRIVER'S POST waits too (and holds a Tomcat thread)

AFTER: the request thread only leaves a note; a sender thread does the slow part

 Driver POST --> [request thread] --> Redis writes --> latest.set(position) --> returns 204 at once
                                                              |
                                                              v   (one slot per rider)
                                             +---------------------------+
                                             | latest = newest position  |  <- new one OVERWRITES unsent old one
                                             +---------------------------+
                                                              |
                              [sender thread, pool of 8] <----+   writes only the NEWEST value to the socket
                                      |
                                      v
                               rider's socket (may be slow; only this sender thread waits)
```

## The 4 ideas to remember

| Idea | In our code | Why |
|---|---|---|
| **Bounded buffer** | `AtomicReference latest`: ONE slot, not a queue | Memory per rider can never grow, however slow the rider is |
| **Latest wins** | `latest.set(...)` overwrites; `getAndSet(null)` takes it | Only the current position matters. Old positions are worthless |
| **Single writer per rider** | `AtomicBoolean draining` + `compareAndSet(false, true)` | One sender at a time, so events stay in order and nobody writes twice at once |
| **Dead client cleanup** | `catch` in `drain` removes the subscriber | A broken connection is forgotten on the next failed write |

### The easy-to-miss race (say this in an interview)
A push can arrive **after** the sender's last `getAndSet` but **before** it sets `draining = false`. That push's `compareAndSet` fails (still draining), so nobody would send it. Fix: after setting `draining = false`, **look at the slot again** and reschedule if it is not empty.

## Decisions

| Choice | Alternative | Why this one | Trade-off |
|---|---|---|---|
| One slot per rider, overwrite | Queue of every position | Bounded memory, no stale backlog | Skipped positions are lost (fine for location) |
| Fixed pool of 8 sender threads | One thread per rider, or the request thread | A slow rider ties up only a sender | 8 stuck riders can occupy all 8 senders (see limits) |
| `trip-ended` goes through the same single writer | Send it directly from the transition thread | Keeps order: last position, then `trip-ended` | Slightly more state (`endedWith`) |
| `Executor` is a constructor argument | Hard-coded pool | A test can pass a `ManualExecutor` | An extra public constructor |

## The slow-consumer toolbox (the interview checklist)
1. **Bounded buffers.** Never an unbounded queue per client.
2. **Drop stale data.** For state like location, the newest value replaces the old (latest wins).
3. **Send timeouts.** A write that takes too long ends the connection (Tomcat/server write timeout; WebSocket sessions in Spring cut clients after about 10 s or 512 KB by default).
4. **Disconnect dead clients.** Remove them on a failed write, on timeout, on completion.
5. **Isolate.** The slow client may hurt only its own sender, never other riders or the driver's request.

## Limits (be honest about these)
- A sender thread that is stuck in a blocked write stays stuck until the server's write timeout ends it. I did not measure that timeout here. With 8 threads, 8 simultaneous stuck riders block pushes to everyone. At scale: more threads, a non-blocking server, or per-write deadlines.
- Positions skipped for a slow rider are gone. Fine for location, not for events that must arrive (that is why `trip-ended` is also stored in Postgres).
- `MockMvc` has no real socket, so the tests prove the **logic** (one task, newest wins, order kept), not real network blocking.

## Why a driver app might use UDP instead of TCP (explained, not built)

```
TCP: delivery is guaranteed and ordered. A lost packet BLOCKS everything behind it.

  sent:      p1   p2   p3   p4   p5
  network:   ok   LOST ok   ok   ok
  app sees:  p1   ....wait for p2 to be re-sent....  p2 p3 p4 p5   <- p3..p5 arrive late (head-of-line blocking)

UDP: no guarantee, no order, no waiting.

  app sees:  p1        p3   p4   p5      <- p2 is simply gone; the rest arrives on time
```
**Why it fits driver location:** a lost position is replaced by the next one a second later. A late position is worthless. So "newest, fast" beats "everything, in order".

| | TCP | UDP |
|---|---|---|
| Delivery | guaranteed, retransmitted | none: it may be lost |
| Order | guaranteed | none |
| Latency under packet loss | spikes (head-of-line blocking) | stays low |
| Connection setup | handshake first | none |
| Fits | trips, payments, anything that must arrive | live positions, voice, video, games |

**The costs (why we still use HTTP):**
- You must handle loss, duplicates and reordering yourself (sequence numbers: ignore a packet older than the last one seen).
- No built-in congestion control, so a bad client can flood the network.
- Many corporate firewalls and some mobile networks block or throttle UDP; NAT traversal is harder.
- No built-in encryption (you add DTLS), and load balancers and gateways support it less.
- **Middle ground:** QUIC / HTTP/3 runs over UDP and gives per-stream delivery without head-of-line blocking.

## Interview points
- "Writing to a socket can block when the client is slow, so the driver's request must never do it. The request thread overwrites a one-slot buffer with the newest position and a sender thread writes it."
- "Latest wins: for live location only the current position matters. A one-slot buffer keeps memory bounded however slow the rider is."
- "One writer per rider through an atomic flag keeps events in order. After releasing the flag I re-check the slot so a push that arrived in the gap is not lost."
- "Slow-consumer protection is bounded buffers, drop stale data, send timeouts, and removing dead clients."
- "A driver app could use UDP: losing one position is fine because the next replaces it, and TCP's retransmission delays fresh positions behind lost ones. I would not use it for trip events, because those must arrive."

**Likely follow-up:** "What if a rider's connection is dead but the server does not know?"
**Short answer:** The server only finds out on a failed write or a timeout. Until then the sender thread may be blocked. So I keep a write timeout, a bounded pool, and an emitter timeout (30 min), and the client reconnects and re-fetches the trip from Postgres.

## What changed in the code
- `realtime/TripStreamRegistry`: `Subscriber` (emitter, `latest` slot, `draining` flag, `endedWith`), `drain`, sender pool, `@PreDestroy`.
- `TripStreamTest`: pushes are asynchronous now, so it polls for up to 3 s (`awaitContent`) instead of reading at once.
- New `TripStreamBackpressureTest` + `ManualExecutor`: five pushes while the sender is stuck produce one task and only the newest position; `trip-ended` arrives after the pending position.

## Self-check (answer aloud)
1. Why does the driver's request thread not call `emitter.send` any more, and what does it do instead?
2. Five updates arrive while a rider's connection is stuck. How many does the rider receive when it recovers, and why is that acceptable?

## Do-not-forget
- Sender pool size 8 is a guess, not measured.
- Integration tests are Checkpoint 10 (`docs/Checkpoint10.md`).
