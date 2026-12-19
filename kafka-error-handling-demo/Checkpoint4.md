# Checkpoint 4: Observe the default failure behavior (~7 min)

**Goal:** don't fix anything. Make the consumer fail on purpose, and watch what Spring Kafka does when you've configured nothing.

### Step 1: two exception classes (new `exception/` package)

```java
package com.sunbreathingcode.kafka_error_handling_demo.exception;

public class PaymentGatewayTimeoutException extends RuntimeException {
    public PaymentGatewayTimeoutException(String message) {
        super(message);
    }
}
```
```java
package com.sunbreathingcode.kafka_error_handling_demo.exception;

public class InvalidOrderException extends RuntimeException {
    public InvalidOrderException(String message) {
        super(message);
    }
}
```
They're two separate classes because Checkpoint 5 treats them differently. One means "try again later", and the other means "retrying can never help".

### Step 2: replace `PaymentService` with this

```java
package com.sunbreathingcode.kafka_error_handling_demo.service;

import com.sunbreathingcode.kafka_error_handling_demo.exception.InvalidOrderException;
import com.sunbreathingcode.kafka_error_handling_demo.exception.PaymentGatewayTimeoutException;
import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    private static final int TRANSIENT_FAILURES = 2;

    // how many times each orderId has been attempted (to simulate a flaky gateway)
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();

    public void charge(OrderEvent event) {
        int attempt = attempts
                .computeIfAbsent(event.orderId(), id -> new AtomicInteger())
                .incrementAndGet();
        log.info("Charge attempt #{} for order {} (scenario={})",
                attempt, event.orderId(), event.scenario());

        if ("INVALID".equals(event.scenario())) {
            throw new InvalidOrderException("Order " + event.orderId() + " is invalid");
        }
        if ("TRANSIENT".equals(event.scenario()) && attempt <= TRANSIENT_FAILURES) {
            throw new PaymentGatewayTimeoutException("Gateway timed out for " + event.orderId());
        }
        log.info("Charged order {}", event.orderId());
    }
}
```

**How the simulation works:**
- `INVALID` always throws. It models bad data that will never succeed.
- `TRANSIENT` throws on the first 2 attempts for that `orderId` and then succeeds. It models a gateway that recovers.
- The counter lives in memory, so **use a new `orderId` for every test**, or restart the app.

### Step 3: run the experiment

Restart the app, then send these **one at a time** with a few seconds between them, watching the logs:

```bash
post() { curl -s -o /dev/null -X POST localhost:8080/orders -H 'Content-Type: application/json' -d "$1"; }

post '{"orderId":"t-1","customerId":"c","amount":5,"scenario":"TRANSIENT"}'
post '{"orderId":"bad-1","customerId":"c","amount":5,"scenario":"INVALID"}'
post '{"orderId":"ok-1","customerId":"c","amount":5,"scenario":"OK"}'
```

### What you should see

| Order             | What happens                                                                                                                                                      |
| ----------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `t-1` (TRANSIENT) | `attempt #1`, `#2` fail, **`#3` succeeds**. The retries are instant, with no delay between them.                                                                  |
| `bad-1` (INVALID) | Attempts **#1 through #10**, all failing, all instant. Then one `ERROR` line from `DefaultErrorHandler`: `Backoff FixedBackOff... exhausted for orders-N@offset`. |
| `ok-1` (OK)       | Processed normally afterward.                                                                                                                                     |

### What this teaches (write these down)

1. **The default is "10 tries, no delay, then give up".** Spring Kafka's default `DefaultErrorHandler` retries 9 more times with 0 ms between attempts. Hammering a struggling gateway 10 times in a few milliseconds doesn't give it time to recover.
2. **After the last attempt the message is skipped.** The bookmark moves past `bad-1`. The only trace is that one log line. **There's no copy, no DLT, and no way to replay it.** That's silent data loss, and it's the main reason you'd configure error handling at all.
3. **It retried a permanent failure 10 times.** `INVALID` can never succeed, so those 9 retries were wasted work. Checkpoint 5 fixes that with exception classification.
4. **The retries happen inside the poll loop, in place.** While one record is retrying, the consumer thread is stuck on it and everything behind it in that partition waits. You can't see the delay here because the retries take only milliseconds. In Checkpoint 5 we add real backoff, and you'll see how a slow retry stalls the partition.

### The sentence to practise

> "Out of the box, Spring Kafka retries a failing record nine times with no delay, then logs an error and skips it. That means a permanently bad message is retried pointlessly and then silently lost."

### Be ready to explain
1. Why does throwing an exception cause a retry, and not a skip? (Because the offset commits only after the listener returns normally.)
2. Why is skipping a record after the last retry dangerous?

Tell me when you've seen all three outcomes. If the log output differs from the table, paste the relevant lines and we'll go to Checkpoint 5.