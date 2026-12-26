package com.sunbreathingcode.ride_hailing_service.realtime;

import com.sunbreathingcode.ride_hailing_service.model.TripStatus;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps one open SSE connection per driver (the rider who watches that driver).
 *
 * Writing to a rider's socket can block when the rider's phone is slow. So the driver's request thread
 * never writes. It only stores the newest position in the rider's "latest" slot, and a small pool of
 * sender threads writes it. If the rider is slow, newer positions overwrite older unsent ones ("latest wins").
 */
@Slf4j
@Component
public class TripStreamRegistry {

    private static final long TIMEOUT_MS = 30 * 60 * 1000L; // 30 minutes, then the client reconnects
    private static final int SENDER_THREADS = 8;

    // key = driverId. Many request threads use this map at once, so it must be a ConcurrentHashMap.
    private final ConcurrentHashMap<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final Executor sender;

    @Autowired
    public TripStreamRegistry() {
        this(newSenderPool());
    }

    // Tests pass their own Executor, for example one that runs tasks only when the test says so.
    public TripStreamRegistry(Executor sender) {
        this.sender = sender;
    }

    private static ExecutorService newSenderPool() {
        return Executors.newFixedThreadPool(SENDER_THREADS, task -> {
            Thread thread = new Thread(task, "sse-sender");
            thread.setDaemon(true); // never keeps the JVM alive on shutdown
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        if (sender instanceof ExecutorService pool) {
            pool.shutdown();
        }
    }

    // Everything we know about one rider's connection.
    private static final class Subscriber {
        final SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        // ONE slot, not a queue: memory per rider is bounded, and a new position replaces an unsent one.
        final AtomicReference<DriverLocationEvent> latest = new AtomicReference<>();
        // true while a sender thread is writing for this rider: guarantees ONE writer at a time (and in order).
        final AtomicBoolean draining = new AtomicBoolean(false);
        volatile TripStatus endedWith; // set once, when the trip finishes
    }

    public SseEmitter subscribe(String driverId) {
        Subscriber subscriber = new Subscriber();
        // remove(key, value): delete ONLY this connection, never a newer one for the same driver.
        subscriber.emitter.onCompletion(() -> subscribers.remove(driverId, subscriber));
        subscriber.emitter.onError(e -> subscribers.remove(driverId, subscriber));
        subscriber.emitter.onTimeout(subscriber.emitter::complete);

        Subscriber previous = subscribers.put(driverId, subscriber);
        if (previous != null) {
            previous.emitter.complete(); // a new connection replaces the old one (app reconnected)
        }
        return subscriber.emitter;
    }

    // Called on EVERY driver location update. Never blocks: one map lookup, one slot write.
    public void pushLocation(String driverId, double lat, double lng) {
        Subscriber subscriber = subscribers.get(driverId);
        if (subscriber == null) {
            return; // nobody is watching: the common case
        }
        subscriber.latest.set(new DriverLocationEvent(lat, lng)); // overwrites an unsent older position on purpose
        scheduleDrain(driverId, subscriber);
    }

    public void close(String driverId, TripStatus finalStatus) {
        Subscriber subscriber = subscribers.remove(driverId);
        if (subscriber == null) {
            return;
        }
        subscriber.endedWith = finalStatus;
        scheduleDrain(driverId, subscriber); // the sender thread writes "trip-ended", after any pending position
    }

    private void scheduleDrain(String driverId, Subscriber subscriber) {
        // Only the caller that flips false -> true starts a sender task. The others just left their data in the slot.
        if (subscriber.draining.compareAndSet(false, true)) {
            try {
                sender.execute(() -> drain(driverId, subscriber));
            } catch (RejectedExecutionException e) {
                subscriber.draining.set(false); // the app is shutting down
            }
        }
    }

    // Runs on a sender thread. A slow rider can block THIS thread, but never the driver's request thread.
    private void drain(String driverId, Subscriber subscriber) {
        try {
            DriverLocationEvent event;
            while ((event = subscriber.latest.getAndSet(null)) != null) {
                subscriber.emitter.send(SseEmitter.event()
                        .name("location")
                        .data(event, MediaType.APPLICATION_JSON));
            }
            TripStatus ended = subscriber.endedWith;
            if (ended != null) {
                subscriber.emitter.send(SseEmitter.event().name("trip-ended").data(ended.name()));
                subscriber.emitter.complete();
                return;
            }
        } catch (Exception e) {
            // The rider's connection is broken. Forget it; the driver's request is not affected.
            log.debug("Stream for driver {} is gone: {}", driverId, e.toString());
            subscribers.remove(driverId, subscriber);
            return;
        }
        subscriber.draining.set(false);
        // A push may have arrived after our last getAndSet but before the line above, and its
        // compareAndSet failed because draining was still true. Look again so that update is not stranded.
        if (subscriber.latest.get() != null || subscriber.endedWith != null) {
            scheduleDrain(driverId, subscriber);
        }
    }
}
