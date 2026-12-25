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
        emitter.onTimeout(emitter::complete);

        SseEmitter previous = emitters.put(driverId, emitter);
        if (previous != null) {
            previous.complete();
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
            emitter.send(SseEmitter
                    .event()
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
