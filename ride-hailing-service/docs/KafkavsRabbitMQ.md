# Kafka vs RabbitMQ: revision notes

## 1. The one-line idea
- **RabbitMQ** is a **post office**. It takes a message and delivers it to the right recipient. Once the recipient has it, it's gone.
- **Kafka** is a **library**. Messages sit on shelves (the log), and readers remember where they stopped. Anyone can come back and re-read.
- AWS says they are **not competing tools**. They were built for different jobs.

## 2. Architecture: the parts
**RabbitMQ**
- **Exchange**: receives the producer's message and decides where it goes.
- **Queue**: holds messages until a consumer takes them.
- **Binding**: the link between an exchange and a queue.
- **Routing key**: a label on the message that the exchange uses to pick the queue.
- Built for **low latency and complex routing**.

**Kafka**
- **Broker**: a server that holds topics.
- **Topic**: a named group of similar messages.
- **Partition**: a smaller slice of a topic. Consumers read from partitions.
- **ZooKeeper** used to manage the cluster. **KRaft** is replacing it and picks the leading partition by consensus.
- Built for **high throughput and streams**.

## 3. How they handle messages
| Topic                              | RabbitMQ                                                 | Kafka                                                                         |
| ---------------------------------- | -------------------------------------------------------- | ----------------------------------------------------------------------------- |
| Who moves the message              | **Push**: the broker pushes to a passive consumer        | **Pull**: the consumer reads and tracks an **offset** (a "last read" counter) |
| Does the producer know it arrived? | Yes, it can monitor delivery                             | No. It publishes and moves on                                                 |
| Priority                           | Supports **priority queues**                             | No priority. All messages are equal                                           |
| After reading                      | Consumer sends an **ACK** and the message is **deleted** | Message **stays** until the retention period ends                             |
| Replay                             | Hard. It's gone once consumed                            | Easy, within the retention window                                             |

- **Ordering (my addition, not on the page):** the page's explanation is thin. In real Kafka, order is guaranteed **only inside one partition**. Use the same message key to keep related messages in order.

## 4. Other differences
- **Performance**
  - Kafka: **millions of messages per second**, because it uses fast sequential disk writes.
  - RabbitMQ: about **thousands per second** per the page. It can reach millions, but only with multiple brokers, and it can slow down when queues back up.
- **Security**
  - RabbitMQ has admin tools for user permissions.
  - Kafka uses **TLS** for encryption and **JAAS** for deciding who can access the broker.
- **Languages and protocols**
  - RabbitMQ supports many languages and **AMQP**, plus legacy **MQTT** and **STOMP**.
  - Kafka has fewer language options and uses a **binary protocol over TCP**.

## 5. What they share
- Both **scale** and are **fault-tolerant**.
- **RabbitMQ scaling:** add more server power or more brokers. A consistent hash exchange can spread the load.
- **Kafka scaling:** add more **partitions**.
- **Fault tolerance**
  - RabbitMQ: clusters replicate queued messages across nodes.
  - Kafka: clusters keep replicas of the log files.
- Both have strong communities. Examples are Kafka Streams and Spring Cloud Data Flow.

## 6. When to pick which
**Pick Kafka when you want:**
- **Replay** of events, or log aggregation.
- **Real-time stream processing** with very low latency and huge volume, such as live monitoring and alerts.

**Pick RabbitMQ when you want:**
- **Complex routing**, with different exchanges and bindings sending data to different apps.
- **Delivery guarantees and sequences**, because the producer knows whether the message was consumed.
- **Legacy protocol support** (MQTT, STOMP) or a wider choice of languages.

## 7. Small facts
- **Does Kafka use RabbitMQ?** No, they are independent. Some teams forward RabbitMQ messages into Kafka so they don't rebuild old pipelines.
- **AWS managed versions:** **Amazon MQ** for RabbitMQ and **Amazon MSK** for Kafka.

## 8. Cheat sheet
|               | RabbitMQ                                   | Kafka                         |
| ------------- | ------------------------------------------ | ----------------------------- |
| Model         | Push, smart broker                         | Pull, log with offsets        |
| Strength      | Routing, priority, delivery guarantees     | Throughput, replay, streaming |
| After consume | Deleted                                    | Kept until retention ends     |
| Scale by      | More brokers or power                      | More partitions               |
| Speed         | Thousands/sec (more with multiple brokers) | Millions/sec                  |

## 9. Link to ride-hailing-service
- Driver positions are **latest-wins** data, so an interviewer will ask whether you'd need a broker at all. In your project, Redis plus SSE covers it.
- Kafka fits if you later want **location history or replay**, which your project lists as out of scope. RabbitMQ fits **routing trip events** to several consumers, such as notifications and billing.
- If someone asks "why not Kafka between ingestion and push?", the honest answer is that position data is disposable and only the newest value matters. Kafka's durability and replay would add cost with no benefit.

## 10. Check questions
**1. Why does RabbitMQ delete a message after the ACK, while Kafka keeps it?**

- RabbitMQ is a **delivery** system. The message is a task to hand over, so once the consumer sends an **ACK** ("got it, processed it"), the broker has finished its job and removes it. This keeps queues small and lets the producer know the message was consumed.
- Kafka is a **log**. A message is a fact that happened, and several consumers may want to read it at different times. Kafka appends it to the log and keeps it until the **retention period** ends, whether or not anyone has read it. Each consumer tracks its own **offset**, so reading doesn't remove anything.
- **Trade-off:** RabbitMQ gets tidy queues and delivery guarantees but loses replay. Kafka gets replay and many independent readers but uses more storage, and it never tells the producer who has read what.

**2. Which would you pick to replay a day of driver locations, and why?**

- **Kafka.** Replay is what it is built for. Every location update is appended to a partition log, and the data stays for the retention period (say 24 hours or more). A consumer can reset its offset to the start of the day and re-read everything, for example to rebuild a trip route or debug a bad match.
- RabbitMQ can't do this, because each message is deleted once consumed. The page's workaround is to resend from the producers, which needs a separate store.
- **Keep it in scope:** in your project, replay is out of scope. The live path uses Redis GEO with latest-wins, because only the newest position matters. Kafka would sit on a separate history path.
- **Partition key:** use `driverId` as the key, so each driver's updates stay in order within one partition.