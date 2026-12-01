# Kafka Event Catalog & Avro Specifications

This document catalogs all Apache Kafka topics, binary serialization contracts (**Apache Avro**), consumer group topologies, and resilience strategies (retries and Dead Letter Topics) in ChatWeb.

---

## 1. Kafka Cluster Architecture

- **Cluster Topology**: 2 Kafka Brokers configured in **KRaft (Kafka Raft Metadata)** mode, eliminating ZooKeeper dependencies.
- **Schema Management**: Confluent Schema Registry (Port `8081`) validates schema evolution and manages binary serialization contracts.
- **Producer Configuration Defaults**:
  - `enable.idempotence = true`: Enforces exactly-once semantic delivery from Spring Boot producers to broker partitions.
  - `acks = all`: Requires full acknowledgment across all in-sync replicas (ISR) before considering an event committed.
  - `compression.type = snappy`: High-performance binary compression minimizing network overhead.
- **Consumer Configuration Defaults**:
  - `partition.assignment.strategy = CooperativeStickyAssignor`: Enables incremental cooperative rebalancing, preventing stop-the-world pauses during consumer node scaling.
  - `session.timeout.ms = 45000` & `heartbeat.interval.ms = 15000`.

---

## 2. Kafka Topic Catalog

| Topic Name | Partitions | Replicas | Serialization | Consumer Group ID | Concurrency | Primary Responsibility |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **`chat-messages`** | 12 | 2 | **Apache Avro** (`ChatMessageAvro`) | 1. `chat-websocket-group`<br/>2. `chat-save-group` | 4 (Realtime)<br/>2 (Batch Save) | Core chat stream: Transports full message lifecycle (`CREATE`, `EDIT`, `REVOKE`, `REACT`) for sub-10ms WebSocket push and batch Write-Behind persistence into MongoDB. |
| **`chat-messages-save-dlt`**| 12 | 2 | **Apache Avro** (`ChatMessageAvro`) | `chat-save-group-dlt` | 2 | Dead Letter Topic (DLT) holding records that failed MongoDB persistence; processed with container-level backoff retry. |
| **`chat-messages-save-parking`** | 12 | 2 | **Apache Avro** (`ChatMessageAvro`) | None (manual recovery) | — | Retains events that DLT processing cannot persist after bounded retries, including the failure and original Kafka location in headers. |
| **`chat-system-messages`** | 6 | 2 | **JSON** (`SystemMessage`) | `system-websocket-group-${random.uuid}` (Dynamic fan-out per node) | 2 | Broadcasts both administrative announcements (`ANNOUNCEMENT`) and user world chat messages (`WORLD_CHAT`) across cluster nodes to `/topic/public`. |
| **`message-update`** | 6 | 2 | **JSON** (`UpdateMessagePayload`) | `message-update-group-id` | 2 | Exclusively dispatches conversation read watermark sync events (`UpdateMessageType.STATUS` / `ReadReceiptResponse`). |
| **`email-messages`** | 3 | 2 | **JSON** (`EmailPayload`) | `email-worker-group` | 1 | Asynchronously delivers all application OTP emails (registration, password reset, email/phone changes, including resends) and individual administrative text emails. |
| **`friend-notifications`**| 6 | 2 | **JSON** (`FriendPayload`) | `friend-websocket-group` | 2 | Pushes real-time friend invitation and acceptance notifications to `/user/queue/notifications`. |

---

## 3. Avro Schema Definition: `ChatMessageAvro`

- **Schema Name**: `ChatMessageAvro`
- **Namespace**: `com.web.backend.kafka.avro`
- **Source File**: `chatweb_be/src/main/resources/avro/ChatMessageAvro.avsc`

```json
{
  "namespace": "com.web.backend.kafka.avro",
  "type": "record",
  "name": "ChatMessageAvro",
  "fields": [
    { "name": "id", "type": ["null", "string"], "default": null },
    { "name": "localId", "type": ["null", "string"], "default": null },
    { "name": "conversationId", "type": ["null", "string"], "default": null },
    { "name": "sender", "type": ["null", "string"], "default": null },
    { "name": "recipient", "type": ["null", "string"], "default": null },
    { "name": "content", "type": ["null", "string"], "default": null },
    { "name": "contentType", "type": ["null", "string"], "default": null },
    { "name": "messageType", "type": ["null", "string"], "default": null },
    { "name": "color", "type": ["null", "string"], "default": null },
    { "name": "replyToId", "type": ["null", "string"], "default": null },
    { "name": "fileUrl", "type": ["null", "string"], "default": null },
    { "name": "fileName", "type": ["null", "string"], "default": null },
    { "name": "fileSize", "type": ["null", "long"], "default": null },
    { "name": "timestamp", "type": ["null", "string"], "default": null },
    { "name": "status", "type": ["null", "string"], "default": null },
    { "name": "isEdited", "type": "boolean", "default": false },
    { "name": "isDeleted", "type": "boolean", "default": false },
    { "name": "isReacted", "type": "boolean", "default": false },
    { "name": "reactions", "type": ["null", { "type": "map", "values": "string" }], "default": null },
    { "name": "actionType", "type": ["null", "string"], "default": null },
    { "name": "notificationId", "type": ["null", "long"], "default": null },
    { "name": "eventId", "type": ["null", "string"], "default": null },
    { "name": "actionBy", "type": ["null", "string"], "default": null }
  ]
}
```

*Binary Serialization Advantage*: Using Apache Avro with Confluent Schema Registry compresses payload sizes up to 70% compared to raw JSON strings, maximizing Kafka broker throughput.

`notificationId` remains nullable in Avro for compatibility with queued records. Message mutation
pushes omit notification identifiers, and `ChatMessageResponse` no longer exposes that field.
`actionBy` becomes `relatedUsername` in the WebSocket envelope, identifying the user who performed
the action. `ChatConsumer` sends edit/revoke/react updates to both participants; the frontend uses
the actor's matching update to complete its pending action. No reaction notification is written to
PostgreSQL. `DatabaseWriteBehindConsumer` persists the reaction map independently in MongoDB.

---

## 4. Resilience & Fault Tolerance Strategies

### 4.1. Fast-Push Consumer Resilience (`@RetryableTopic`)
Implemented in `ChatConsumer.java`:
```java
@RetryableTopic(
    attempts = "10",
    backoff = @Backoff(delay = 200, multiplier = 2, maxDelay = 30000),
    sameIntervalTopicReuseStrategy = SameIntervalTopicReuseStrategy.SINGLE_TOPIC,
    dltStrategy = DltStrategy.NO_DLT,
    autoCreateTopics = "true",
    kafkaTemplate = "avroChatKafkaTemplate",
    numPartitions = "12",
    replicationFactor = "2"
)
@KafkaListener(topics = "${spring.kafka.topic.chat.messages}", groupId = "${spring.kafka.topic.chat.messages-group-id}")
public void listenChatMessages(
    @Payload ChatMessageAvro message,
    @Header(name = KafkaHeaders.RECEIVED_KEY, required = false) String conversationKey) { ... }
```
- Transient routing failures are retried for up to 10 attempts, starting at 200ms with exponential
  backoff capped at 30 seconds. The frontend's 30-second confirmation timeout can expire first; it
  treats the result as unconfirmed and accepts a later update without automatically resending.

### 4.1b. Consumer-Side Idempotency via `ConsumerDeduplicationService`
Consumers (`ChatConsumer`, `FriendConsumer`, `UpdateMessageConsumer`, and `EmailConsumer`) use `ConsumerDeduplicationService.executeOnce()` to claim work before processing and record completion only after the side effect succeeds.

- **Redis key**: `kafka:dedup:v2:{consumerName}:{eventId}`. Legacy keys are not trusted as completed work because the old implementation wrote them before processing.
- **Processing**: `SET NX` stores a unique `PROCESSING:{token}` value with a 30-second lease. Configure the lease with `app.kafka.dedup.processing-ttl`. A dedicated scheduler renews it every one-third of the lease while the action runs. A crashed worker stops renewing, allowing redelivery to acquire the expired claim.
- **Already processing**: A concurrent delivery throws for retry; it is never acknowledged as completed merely because a processing key exists.
- **Completion**: A Redis Lua compare-and-set replaces the owning token with `COMPLETED`, then the listener may finish successfully. Email's manual acknowledgement runs after this step, so an offset commit failure retains the completion marker.
- **Failure**: Token-checked Lua deletion releases only the current owner's claim. Cleanup failure preserves the original processing exception. A stale worker cannot delete or complete a replacement worker's claim.
- **Completion retention**: 10 minutes for real-time push consumers (`chat_push`, `friend_push`, `message_push_update`); 24 hours for email (`email`). Replays after this retention can execute again.
- **Chat identity**: `ChatProducer` assigns a UUID `eventId` per new Avro event and preserves it when the same payload is republished. Different edits or reactions on the same message therefore have different identities. The nullable field defaults to `null` for old records; those records are delivered without Redis deduplication rather than incorrectly suppressing valid updates.
- **Retry window**: Chat, friend, and read-receipt push now use 10 attempts with exponential backoff capped at 30 seconds; email retains 10 attempts spaced 30 seconds apart. Their default retry windows exceed the default processing lease. If changing the lease, keep the retry window long enough for a crashed owner's lease to expire. Retry listeners explicitly use the matching JSON/Avro template and the main topic's partition count.

The guarantee is at-least-once processing with retained completion markers, not exactly-once external delivery. SMTP/WebSocket side effects can repeat after a crash between delivery and recording completion, or after partially completing a multi-recipient action. The existing `NO_DLT` policy still ends processing after retries are exhausted.

Deploy the updated producer and consumers together; avoid running old and new deduplication implementations concurrently in one consumer group. The Avro field is compatible with old/new readers, but the old consumer's `messageId:action` deduplication key still suppresses distinct updates.

### 4.2. Database Write-Behind Batching & DLT Strategy
Configured in `KafkaConfig.java` and executed in `DatabaseWriteBehindConsumer.java`:

1. **Unordered Bulk Insert & Upsert**:
   - Gathers batches of up to 200 records per poll (max wait 500ms) and executes bulk operations against MongoDB collection `messages` using `BulkOperations.BulkMode.UNORDERED`:
     - **`CREATE`**: `bulkOps.insert(entity)`
     - **`EDIT`**: `bulkOps.upsert(query, buildEditUpdate(avro))`
     - **`REVOKE`**: `bulkOps.upsert(query, buildRevokeUpdate(avro))` (wipes content, unsets attachments/reactions, sets `isDeleted = true`)
     - **`REACT`**: `bulkOps.upsert(query, buildReactUpdate(avro))`
     ```java
     BulkOperations bulkOps = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, ChatMessage.class);
     // append inserts/upserts according to avro.getActionType()
     bulkOps.execute();
     ```

2. **Accurate Bulk Operation Error Handling (`retryBulkFailuresIndividually`)**:
   - In MongoDB `BulkOperations.BulkMode.UNORDERED`, all non-failing operations in the batch succeed and commit independently.
   - When a `BulkOperationException` occurs, `retryBulkFailuresIndividually(payloadsToSave, boe)` iterates strictly through `boe.getErrors()`.
   - For each failed element:
     - Ignores duplicate key errors (`code == 11000`) only for `CREATE` deliveries, because message IDs are unique and duplicate creates are expected on replay. A duplicate-key failure during a mutation must not be mistaken for a successful update.
     - Retries the indexed failed operations individually. When these retries succeed, already successful operations are not repeated.
     - An individual retry failure propagates to the Kafka error handler. The container can retry the original batch and eventually transfer its records to the save DLT; this may redeliver operations that already succeeded.
     - Missing/out-of-range error indices propagate instead of silently acknowledging an unknown result. An unindexed `DuplicateKeyException` causes individual checks of the batch rather than assuming that every write succeeded.

3. **DLT Persistence Consumer & Container-Level Retry**:
   - Main-batch failures receive four retries at 500ms intervals, then transfer to `chat-messages-save-dlt`.
   - `DatabaseWriteBehindConsumer.handleDltPersistence()` listens on `chat-messages-save-dlt` with group `chat-save-group-dlt`.
   - MongoDB connectivity/resource failures, recoverable failures, and transient data-access errors (including wrapped causes) retry at five-second intervals without a fixed attempt limit. The affected DLT partition waits for recovery; the independent realtime consumer continues running.
   - Other failures retry five times at five-second intervals, then move to `chat-messages-save-parking`. Classified fatal exceptions, including invalid arguments, move there immediately.
   - Moving a record to either recovery topic waits for a successful Kafka send result. A failed transfer is not considered recovery, leaving the source delivery pending for retry. Payload, key, and Kafka failure/origin headers accompany the retained event.
   - Batch and DLT consumer groups use `auto.offset.reset=earliest` when they have no valid committed offset. Existing committed offsets continue to apply; this does not rewind running consumer groups.
   - The DLT consumer polls one record at a time with a five-minute max poll interval. This bounds per-poll retry work while reconnecting to MongoDB.

4. **Retention and manual recovery**:
   - Both save recovery topics use `cleanup.policy=delete`, `retention.ms=-1`, and `retention.bytes=-1`. They retain events until explicit cleanup, rather than expiring them under the broker's default retention. Compaction must not be enabled because the key is a conversation ID shared by many events.
   - `spring.kafka.admin.modify-topic-configs=true` applies declared topic configurations to existing topics as well as creating new ones. Ensure Kafka Admin has permission to describe and alter topic configs, and check startup logs/effective broker settings before relying on retention. Two replicas require a two-broker environment.
   - There is deliberately no automatic consumer for `chat-messages-save-parking`. Inspect the payload, original topic/partition/offset, and exception headers; correct the cause; then replay selected records to the **save DLT**, preserving the conversation key. Replaying onto `chat-messages` would also repeat realtime delivery.
   - Inspect the current MongoDB message before replaying old mutations. This change does not add message versions or ordering protection: an older edit/reaction can overwrite newer state if replayed blindly. Replaying `CREATE` for an existing ID is ignored.
   - Keep parked records until persistence has been checked. Replaying or acknowledging a record does not physically delete it from Kafka. Watch disk usage and plan explicit cleanup after recovery.
   - This policy improves recovery while Kafka remains durable/available; it does not provide an atomic Kafka-to-MongoDB transaction or exactly-once effects.

5. **Metrics and alerts**:
   - `/actuator/prometheus` exports `chat_persistence_delivery_failures_total`, `chat_persistence_recoveries_total`, and `chat_persistence_recovery_failures_total`, tagged by `stage=batch|dlt`. Recovery counts mean a successful transfer to DLT/parking, not a completed MongoDB write. Delivery failure counts include repeated attempts.
   - Persistence consumer factories bind Kafka client metrics with `persistence_stage=batch|dlt`, including `kafka_consumer_fetch_manager_records_lag_max`.
   - `chatweb_be/prometheus/chat-persistence-alerts.yml` covers recovery publish failures, parked records, repeated delivery failures, and sustained consumer lag. Compose mounts the rule file and `prometheus.yml` loads it. Enable the existing `monitoring` profile to evaluate these alerts.
   - Rules appear in the Prometheus alerts UI. External notifications require an Alertmanager/Grafana notification route; none is configured or sent by this change.

#### Recovery verification

Run backend tests with `./mvnw test`. Focused coverage:

```sh
./mvnw test -Dtest=DatabaseWriteBehindConsumerTest,DatabaseWriteBehindRecoveryTest,KafkaConfigTest,KafkaTopicConfigTest
```

Tests cover partial bulk failures, failed individual retries for all four actions, duplicate creates
versus failed mutations, missing failure indices, retained-topic configuration, outage retries beyond
the previous five-retry limit, parking payload/origin headers, and failed Kafka recovery publication.

From `chatweb_be/prometheus`, validate and test the alert rules with Prometheus's `promtool`:

```sh
promtool check rules chat-persistence-alerts.yml
promtool test rules chat-persistence-alerts.test.yml
```

The fixtures cover firing on failures/lag and avoiding false alerts for healthy traffic, normal
batch-to-DLT transfers, and lag in unrelated realtime consumers.

For an infrastructure check, use disposable messages in an isolated deployment: stop MongoDB, send
messages/mutations, observe save DLT failures/lag, then restore MongoDB and verify persistence. Force a
non-recoverable payload in the save DLT and verify parking; deny recovery-topic publication and verify
that the source offset is not advanced past that record. Unit tests mock Kafka sends and do not replace
this live broker check.

### 4.3. Unified Email Dispatch

Application email producers submit tasks to `email-messages`; only `EmailConsumer` calls the SMTP
`EmailService`:

| Entry point | Dispatch path | Payload type |
| --- | --- | --- |
| Registration/password reset, including resends | `AuthenticationServiceImpl` → `EmailProducer.sendOtpEmailTask()` | `OTP` |
| Email/phone changes, including resends | `UserServiceImpl` → `EmailProducer.sendOtpEmailTask()` | `OTP` |
| `POST /api/admin/emails/send` | `AdminEmailController` → `AdminServiceImpl.sendEmail()` → `EmailProducer.sendTextEmailTask()` | `TEXT` |

The existing `EmailPayload` includes an `eventId`. `EmailConsumer` uses the shared Redis
deduplication service with a 24-hour completion marker, calls the matching SMTP method, then manually
acknowledges the delivery. The existing retry-topic policy remains 10 total attempts with 30-second
backoff and `NO_DLT`; the chat save DLT/parking policy does not apply to email.

OTP tasks additionally carry `otpRedisKey`, populated by the issuing service with the exact Redis key
it wrote. All registration/password-reset/email-change/phone-change paths, including resends, supply
this context. `TEXT` tasks do not need it. OTP values, Redis key formats, TTLs, and resend cooldowns
retain their existing behavior.

Before each OTP SMTP attempt, inside the consumer's deduplication action,
`EmailOtpValidationService` reads that key using the application's typed Redis template:

- Registration: the key must match `register:{recipient}` and its `RegisterData` must match the code,
  username, and recipient.
- Password reset: the key must match `otp:PASSWORD_RESET:{username}` and its value must match the code.
- Email/phone changes: the key must match the corresponding purpose and username, and the stored
  code/target pair must be valid. Email-change tasks must also match the pending target email.
- Missing keys (expired, consumed, or cancelled), replaced codes, malformed state, and missing/invalid
  task context skip SMTP. The skipped event is marked completed and acknowledged; it is not retried.
- Redis read errors propagate instead of sending without validation. The event remains unacknowledged
  and follows the existing email retry policy. A retry rechecks current OTP state before attempting SMTP.

Redis TTL is the authoritative expiration source; no second expiration timestamp is introduced.
Validation observes state immediately before sending. A resend or expiration can still happen after
that read or during SMTP delivery; this change does not lock resend requests for the duration of SMTP.

Older JSON tasks still deserialize, but legacy `OTP` records without `otpRedisKey` are skipped because
their validity cannot be established. Users must request a fresh code for such outstanding requests.
Legacy `TEXT` records continue to work. Deploy producer and consumer updates together; old consumer
instances do not enforce the new freshness check.

SMTP timeouts are declared in both `application-dev.yml` and `application-prod.yml`. Supply the
following environment variables (or entries in the locally imported `.env`); the profile placeholders
and Docker Compose forwarding do not define fallback values:

| JavaMail property | Required environment variable | Example value |
| --- | --- | --- |
| `mail.smtp.connectiontimeout` | `MAIL_SMTP_CONNECTION_TIMEOUT_MS` | 5000 ms |
| `mail.smtp.timeout` | `MAIL_SMTP_READ_TIMEOUT_MS` | 10000 ms |
| `mail.smtp.writetimeout` | `MAIL_SMTP_WRITE_TIMEOUT_MS` | 10000 ms |

These are connection/read/write operation timeouts, not an overall end-to-end delivery deadline.
Docker Compose forwards the three configured environment values to the backend container.
SMTP failures propagate through `EmailService` into the existing consumer retry flow. A timeout can
occur after an SMTP server accepted a message, so retry still has at-least-once delivery semantics.

Dispatch methods currently do not await the `CompletableFuture` returned by `EmailProducer`. The
administrative endpoint retains its existing HTTP 200 response and one-recipient request format. This
response does not confirm broker acceptance or SMTP delivery. Asynchronous publication failures are
logged by the producer; they cannot change an HTTP response that has already been returned. The
chosen API behavior remains fire-and-forget. Email delivery deliberately retains `NO_DLT`: after the
configured retry attempts are exhausted, no email DLT/parking topic is populated and no automatic
recovery from such a topic is available. Inspect application logs for failed delivery; for OTP, request
a fresh code rather than replaying a stale task. This decision does not change chat persistence recovery.

Focused checks:

```sh
./mvnw test -Dtest=MailTimeoutConfigTest,EmailOtpValidationServiceTest,EmailProducerTest,EmailConsumerTest,EmailServiceTest,PayloadTest,AuthenticationServiceTest,UserServiceTest,ConsumerDeduplicationIntegrationTest
```

| Scenario | Automated evidence |
| --- | --- |
| Development/production SMTP settings and overrides | `MailTimeoutConfigTest` binds the effective JavaMail sender properties. |
| SMTP accepts a connection but never replies | `MailTimeoutConfigTest` uses a loopback-only fake SMTP server and verifies a socket read timeout reaches the caller. |
| OTP and text SMTP sends fail, then recover | `ConsumerDeduplicationIntegrationTest` uses real Redis claims and simulated SMTP failures: no ACK on failure, claim released, successful retry completed, later redelivery skipped. |
| OTP expires while queued | The integration test waits for a real Redis registration-key TTL to expire and verifies no SMTP call. |
| OTP is consumed or replaced before delivery | Integration tests verify skipped SMTP, completed dedup markers, and ACK for obsolete tasks. |
| OTP is replaced between SMTP failure and retry | An integration test changes the Redis code after failure and verifies the retry skips the old code. |
| Redis fails during OTP validation | Unit tests verify failure propagation without SMTP or ACK. |
| Registration/password/email/phone task context | Service and payload tests verify Redis keys and JSON compatibility; validation tests cover active, replaced, malformed, and missing state. |

The SMTP stall test opens only a local test socket. Other SMTP success/failure paths use mocks; no
email is delivered to an external server. These checks do not run a live Kafka broker or wait through
the retry-topic schedule. For a disposable deployment check, use the existing retry/error logs to
verify the configured attempt limit and `NO_DLT` behavior; it does not provide a post-exhaustion queue.
