# Checkpoint 5: Retry with backoff and exception classification (~10 min)

**Goal:** replace Spring's "10 instant tries, then silently skip" with a deliberate policy:
- **Transient errors** are retried with growing delays.
- **Permanent errors** are not retried at all.

Your Checkpoint 4 app may still be running. Stop it first (Ctrl+C in its terminal), or the new one will fail with `Port 8080 was already in use`.

### Step 1: new file `config/KafkaErrorHandlingConfig.java`

```java
package com.sunbreathingcode.kafka_error_handling_demo.config;

import com.sunbreathingcode.kafka_error_handling_demo.exception.InvalidOrderException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

@Configuration
public class KafkaErrorHandlingConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandlingConfig.class);

    @Bean
    public DefaultErrorHandler errorHandler() {
        // 3 retries: wait 1s, then 2s, then 4s
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(3);
        backOff.setInitialInterval(1000L);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(10_000L);

        DefaultErrorHandler handler = new DefaultErrorHandler(backOff);

        // permanent failure: do not retry, give up immediately
        handler.addNotRetryableExceptions(InvalidOrderException.class);

        // log every failed delivery attempt
        handler.setRetryListeners((record, ex, attempt) ->
                log.warn("Delivery attempt {} failed for key={} partition={} offset={}: {}",
                        attempt, record.key(), record.partition(), record.offset(), ex.getMessage()));
        return handler;
    }
}
```

I kept it in a separate class from `KafkaConfig`, which holds the topics. That way "infrastructure" and "error policy" are easy to find and explain.

**What each piece means:**
- **`DefaultErrorHandler`** is the object that decides what to do when your `@KafkaListener` method throws.
- **`ExponentialBackOffWithMaxRetries(3)`** means 3 retries after the first failure (4 deliveries in total), waiting 1s, 2s, then 4s. The `multiplier` of 2 doubles each wait. `maxInterval` caps how long any single wait can get.
- **`addNotRetryableExceptions`** lists exceptions that skip the retry loop entirely.
- **Retry listener** is a callback that runs after every failed attempt. It's how you make retries visible.
- **Wiring:** you don't have to connect the handler to the listener. Spring Boot picks up a `CommonErrorHandler` bean and applies it to the listener automatically. The run below confirms this.

### Step 2: run and verify

Use new orderIds, because the in-memory attempt counter remembers the old ones:

```bash
post() { curl -s -o /dev/null -X POST localhost:8080/orders -H 'Content-Type: application/json' -d "$1"; }
post '{"orderId":"t-2","customerId":"c","amount":5,"scenario":"TRANSIENT"}'
sleep 6
post '{"orderId":"bad-2","customerId":"c","amount":5,"scenario":"INVALID"}'
```

**What my test run showed (yours should look the same):**

| Order   | Log timestamps                                                   | Meaning                                                              |
| ------- | ---------------------------------------------------------------- | -------------------------------------------------------------------- |
| `t-2`   | attempt 1 at `:34.1`, attempt 2 at `:35.2`, attempt 3 at `:37.3` | Gaps of about **1s then 2s**, then it **succeeds** on the third try. |
| `bad-2` | one attempt, then `Backoff ... exhausted`                        | **No retries.** It failed once and was handled right away.           |

Compare that to Checkpoint 4, where `bad` took 10 attempts in a few milliseconds.

### Step 3: see the blocking problem
Retries run on the consumer's thread, so a record that's retrying holds up everything behind it in the same partition. To see it, send a slow-retrying order and several quick ones straight after:

```bash
post '{"orderId":"t-3","customerId":"c","amount":5,"scenario":"TRANSIENT"}'
for i in 1 2 3 4 5 6; do post "{\"orderId\":\"fast-$i\",\"customerId\":\"c\",\"amount\":5,\"scenario\":\"OK\"}"; done
```
Watch the log. Any `fast-*` order that lands on the **same partition** as `t-3` will wait about 3 seconds before it's processed. Orders on other partitions go through immediately. (Check the `partition=` values in the log.)

### Design decisions and trade-offs

| Decision                                       | Why                                            | Trade-off                                                                                                                        |
| ---------------------------------------------- | ---------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------- |
| Exponential backoff, not a fixed or zero delay | Gives a struggling dependency time to recover  | A longer wait stalls the partition                                                                                               |
| Classify exceptions                            | Retrying `InvalidOrderException` is pure waste | You must maintain the list, and a misclassified exception loses its chance to recover                                            |
| Blocking retry on the consumer thread          | Simple, and keeps messages in order            | The partition is stuck while it retries. The non-blocking alternative is `@RetryableTopic`, which we'll talk about but not build |

**Gotcha to mention in the interview:** total retry time must stay well below `max.poll.interval.ms` (default 5 minutes). If the consumer is stuck retrying for longer than that, the broker decides it's dead and **rebalances the group**, and the same messages get redelivered to someone else.

### What's still wrong
After the last retry, the record is **still skipped and lost**. The `bad-2` message is gone, with only a log line as a trace. That's the gap Checkpoint 6 closes with a dead-letter topic.

### Be ready to explain
1. Why do `INVALID` and `TRANSIENT` need different handling?
2. What happens to other messages in the same partition while one is retrying?
3. What's the risk if the backoff is too long?

Tell me when you've seen the 1s and 2s gaps and the single-attempt `bad` order. We'll go to Checkpoint 6 next.