# Architecture Decision Records (ADR)

This document captures the critical architectural and design decisions made throughout the lifecycle of the **ChatWeb** platform, detailing the context, decisions, rationale, trade-offs, and verification mechanisms for each choice.

---

## ADR-01: Polyglot Persistence Strategy

### Context
A real-time communication platform handles diverse data structures with opposing performance and integrity characteristics:
- **Relational & Auth Data**: User credentials, role-based permissions (RBAC), friend relationships, and addresses demand strict ACID guarantees, uniqueness constraints, and foreign key integrity.
- **Message Data**: Chat messages and reactions generate high-frequency writes, flexible payload formats (text, media URLs, metadata), and require cursor-based pagination and automated retention policies.
- **Ephemeral State & Cache**: Active WebSocket routing sessions, online presence, rate-limiting windows, idempotency locks, and token revocation blacklists require sub-millisecond in-memory lookups.

A single unified database would either suffer from relational I/O bottlenecks during peak messaging traffic or compromise relational consistency.

### Decision
Adopt a **Polyglot Persistence** architecture partitioning storage across three purpose-built engines:
1. **PostgreSQL 16+**: Authoritative storage for `users`, `roles`, `permissions`, `role_has_permission`, `friendships`, `addresses`, `notifications`, and `reports`.
2. **MongoDB 7+**: Document store for `messages`, `read_receipts`, and `system_message`.
3. **Redis Stack**: In-memory key-value and data structure store managing distributed session routing, Cuckoo Filters, sliding-window rate limit logs, presence sets, unread notification caches, and transient tokens.

### Trade-offs
- **Advantages**: Peak throughput and optimal storage models for each workload; high message write volume does not degrade user authentication or friendship queries.
- **Disadvantages**: System complexity increases with three database technologies to operate and monitor; cross-database transactions cannot be executed atomically; eventual consistency is maintained asynchronously via Kafka event streaming.

---

## ADR-02: Decoupled Real-Time Push and Persistence via Kafka Dual Consumer Groups

### Context
When User A transmits a private message to User B:
- If the backend synchronously persists the message to MongoDB before pushing it over WebSocket, end-to-end message latency is directly tied to database disk write performance. Database contention or slow I/O blocks user-perceived delivery.
- If the backend pushes the message over WebSocket directly without durable buffering, database outages or write spikes can lead to silent message loss.

### Decision
Implement the **Write-Behind Pattern** using **Apache Kafka** with **Dual Competing Consumer Groups** listening to the `chat-messages` topic:

```mermaid
sequenceDiagram
    autonumber
    actor Client as Client A
    participant Backend as ChatController / ChatService
    participant Kafka as Kafka (chat-messages)
    participant FastPush as ChatConsumer (chat-websocket-group)
    participant BatchSave as DBWriteBehindConsumer (chat-save-group)
    participant Mongo as MongoDB (messages)
    actor Recipient as Client B

    Client->>Backend: CREATE / EDIT / REVOKE / REACT (WebSocket)
    Backend->>Backend: Validate, rate limit, deduplicate CREATE by localId
    Backend->>Kafka: Publish ChatMessageAvro to "chat-messages"
    
    par Stream 1: Fast-Push (<10ms latency)
        Kafka->>FastPush: Consume ChatMessageAvro
        FastPush->>FastPush: ConsumerDeduplicationService.executeOnce(eventId, action)
        alt Action is CREATE
            FastPush->>Recipient: Dispatch via WebSocket (/user/queue/messages)
            FastPush->>Client: Echo message with localId (/user/queue/messages)
        else Action is EDIT / REVOKE / REACT
            FastPush->>Recipient: Dispatch via WebSocket (/user/queue/notifications)
            FastPush->>Client: Confirm update (/user/queue/notifications)
        end
    and Stream 2: Write-Behind (Bulk Persistence)
        Kafka->>BatchSave: Poll batch of up to 200 records
        BatchSave->>Mongo: Bulk unordered insert (CREATE) / upsert (EDIT, REVOKE, REACT)
    end
```

1. **Fast-Push Stream (`chat-websocket-group`)**:
   - Single-record consumption configured with `concurrency = 4` and `@RetryableTopic` backoff (10 attempts, starting at 200ms and doubling up to 30 seconds).
   - Resolves target server nodes and pushes real-time payloads to both participants (`/user/queue/messages` for new chat messages, `/user/queue/notifications` for edits, revocations, and reactions). The frontend completes a mutation when its matching consumer update arrives; the service sends no extra success ACK.
2. **Write-Behind Stream (`chat-save-group`)**:
   - Batch consumption configured with `concurrency = 2`, polling up to 200 messages per batch with a 500ms max fetch wait.
   - Executes non-blocking unordered bulk operations into MongoDB: `bulkOps.insert()` for `CREATE`, and `bulkOps.upsert()` for `EDIT`, `REVOKE`, and `REACT`.
   - On `BulkOperationException`, indexed failed records are retried individually; duplicate creates are ignored. An unsuccessful individual retry propagates to Kafka rather than acknowledging a partial failure, so container retries can redeliver the batch.
   - Persistent failures move to `chat-messages-save-dlt`. Connectivity/transient database failures retry every five seconds until recovery; other failures receive bounded retries and move to `chat-messages-save-parking` for manual inspection/replay. Both topic transfers require a successful Kafka send result.
   - Both recovery topics retain events until explicit cleanup. Metrics and Prometheus rules expose failed persistence, failed transfers, parked records, and consumer lag. See the [recovery policy](../api/kafka-event-catalog.md#42-database-write-behind-batching--dlt-strategy).

### Trade-offs
- **Advantages**: Sub-10ms delivery to online users; MongoDB is insulated from traffic spikes by Kafka's durable disk-backed buffer; bulk database writes minimize network round trips and indexing overhead.
- **Disadvantages**: In extreme scenarios where MongoDB crashes simultaneously with a broker disruption, a message might appear on the recipient's screen briefly before being permanently committed to disk (mitigated by the DLT rescue consumer).
- The two consumer groups run independently, so a WebSocket confirmation does not confirm MongoDB persistence. Missing confirmations are treated as uncertain on the frontend and reconciled by reads, without automatic mutation replay. Reactions persist in the message document, without creating PostgreSQL notification rows.

---

## ADR-03: Multi-Node WebSocket Session Routing via Redis Hash & Server Pub/Sub

### Context
In a clustered backend environment behind a load balancer, WebSocket connections are persistent and stateful. User A might be connected to `Server-1`, while User B is connected to `Server-2`. When User A sends a message to User B, `Server-1` cannot directly access the WebSocket session maintained in `Server-2`'s memory.

### Decision
Implement a distributed routing fabric using **Redis Hash** and **Redis Pub/Sub**:
1. **Session-to-Server Mapping**:
   - Upon connection, each backend node identifies itself with a unique `ServerIdentity.SERVER_ID` (generated or host-derived).
   - The user's active node mapping is recorded in Redis Hash `ws:routing:servers:{username}`.
2. **Targeted Dispatching (`WebSocketRoutingService`)**:
   - When a message must be sent to a user, the service inspects `ws:routing:servers:{username}`:
     - **Local Delivery**: If the user holds active sessions on the current node, the frame is dispatched directly to the local session.
     - **Cross-Node Delivery**: If the user is connected to a different node, the message is encapsulated in a `RedisWsMessage` and published to `channel:server:{targetServerId}`.
     - The target node, which subscribes exclusively to its own server channel, receives the payload and delivers it to the connected client.

### Trade-offs
- **Advantages**: Enables horizontal scaling of backend WebSocket servers without sticky sessions; avoids broadcasting messages to all servers in the cluster (zero broadcast storm).
- **Disadvantages**: Introduces a minor Redis Pub/Sub network hop for cross-server message deliveries.

---

## ADR-04: Two-Tier Rate Limiting Strategy

### Context
A public-facing chat application is vulnerable to automated credential brute-forcing, message flooding, and denial-of-service (DoS) attacks. Relying solely on application-level checks wastes JVM threads and CPU cycles on illegitimate requests, while relying solely on IP-level ingress limits fails to distinguish between legitimate users sharing a NAT/proxy network.

### Decision
Deploy a complementary **Two-Tier Rate Limiting Architecture**:

| Tier | Enforcement Point | Strategy & Rules | Target Protection |
| :--- | :--- | :--- | :--- |
| **Tier 1: Ingress** | Nginx (`ngx_http_limit_req_module`) | - Auth Zone: `10r/m` (burst 5)<br/>- Global Zone: `30r/s` (burst 20) | Drops volumetric attacks at the edge before consuming backend compute resources. |
| **Tier 2: Application** | Spring Boot (`@RateLimit` Aspect + Redis Lua) | Sliding Window Log algorithm executed atomically in Redis.<br/>- REST: Scoped per user / IP (`/api/friends/*`, `/api/messages/upload/*`).<br/>- WebSocket STOMP: `ws_chat_send` (30/m), `ws_chat_typing` (60/m), `ws_chat_world` (1 msg / 15s). | Fine-grained limits scoped by authenticated `username` or client IP. |

The application tier executes a custom Redis Lua script implementing the Sliding Window Log algorithm:
1. Removes expired request timestamps using `ZREMRANGEBYSCORE`.
2. Computes the count of requests within the active window using `ZCARD`.
3. If under the limit, records the current epoch timestamp with `ZADD` and permits the request.
4. If over the limit, rejects the request immediately with HTTP 429 Too Many Requests (or STOMP error frame).

---

## ADR-05: Multi-Tier Idempotency & Message Deduplication Engine

### Context
In unstable mobile networks or high-latency environments, clients frequently retry requests when an acknowledgment (ACK) is delayed or temporarily dropped. Without idempotency guardrails, retried requests cause duplicated chat messages, duplicate friend requests, and repeated file uploads to cloud storage.

### Decision
Implement end-to-end deduplication across REST, WebSocket, Kafka Consumers, and Database tiers:
1. **REST API Idempotency (`@Idempotent`)**:
   - Applied to state-mutating endpoints (`/api/friends/request`, `/api/friends/accept`, `/api/messages/upload/*`).
   - Clients supply an `X-Idempotency-Key: <UUID>` header (automatically injected by frontend `apiClient.js`).
   - `IdempotentAspect` enforces a 2-phase lifecycle using Redis key `idempotent:{keyPrefix}:{username|anonymous}:{idempotencyKey}`:
     - Phase 1: Stores `"PROCESSING"` via `SETNX`. Duplicate concurrent requests are rejected with HTTP 409 Conflict.
     - Phase 2: On completion, stores `"COMPLETED:" + serializedJson` with the configured TTL (300–600s). Re-submissions within the TTL immediately receive the cached `200 OK` response payload.
2. **WebSocket STOMP Deduplication (`ws:dedup`)**:
   - Clients optionally generate a client-side `localId` (UUID v4) for every message draft.
   - Upon receiving a `/app/chat/sendPrivateMessage` frame, the backend attempts `SETNX ws:dedup:{sender}:{localId}` with a 300-second TTL.
   - If the key already exists, the server silently acknowledges the message without publishing duplicate events to Kafka or dispatching duplicate alerts to the recipient.
3. **Database Bulk Insert/Upsert Deduplication**:
   - MongoDB unique index constraints handle edge cases during Write-Behind batch processing.
   - `DatabaseWriteBehindConsumer` catches `DuplicateKeyException` (code 11000) during unordered bulk operations, safely ignoring duplicates without failing the entire batch.
4. **Kafka Consumer Deduplication (`ConsumerDeduplicationService`)**:
   - Consumers (`ChatConsumer`, `FriendConsumer`, `UpdateMessageConsumer`, `EmailConsumer`) invoke `executeOnce(consumerName, eventId, completedTtl, action)` using Redis key `kafka:dedup:v2:{consumer}:{eventId}`.
   - A unique token claims a 30-second processing lease, renewed while the action runs. Busy deliveries retry; a crashed owner stops renewing so another delivery can take over after expiry.
   - Token-checked Lua marks completion only after the action succeeds. Completed markers last 10 minutes for push and 24 hours for email; manual email acknowledgement occurs after completion. Failure releases only the current owner, preserving a replacement worker or a completed marker.
   - Chat uses a UUID per event, distinct from the message ID, so repeated edits and reactions are not conflated. Old Avro records without an event ID are delivered without Redis deduplication.
   - Delivery remains at least once: a crash after an external side effect but before recording completion can repeat that side effect.

---

## ADR-06: Distributed 5-Second Presence Debounce Queue & Zombie Session Cleanup

### Context
When a user refreshes a browser tab (F5) or experiences momentary Wi-Fi/cellular handoff, their WebSocket session disconnects and immediately reconnects within 1 to 2 seconds. If the backend immediately transitions the user's status to `is_online = false` and broadcasts an offline alert to their friend list, friends' clients experience rapid "presence flapping" (online $\rightarrow$ offline $\rightarrow$ online). Furthermore, if a backend server crashes abruptly without firing `SessionDisconnectEvent`, stale sessions can remain orphaned indefinitely.

### Decision
Implement a **Distributed Presence Debounce Queue** combined with **Zombie Session Cleanup**:

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant WS as WebSocketListener
    participant Redis as Redis (online_users_count & presence:offline_queue)
    participant Scheduler as SessionCleanupScheduler
    participant DB as PostgreSQL
    actor Friends as Connected Friends

    Client->>WS: DISCONNECT (Tab closed or page refresh)
    WS->>Redis: HINCRBY online_users_count {username} -1
    alt Sessions Remain (count > 0)
        WS->>WS: Log remaining session count (No state change)
    else No Active Sessions (count <= 0)
        WS->>Redis: ZADD presence:offline_queue {score = now + 5000ms} {username}
        note over WS, Redis: User queued for offline transition in 5 seconds
    end

    opt Reconnection Within 5 Seconds (F5 complete)
        Client->>WS: CONNECT (New tab initialized)
        WS->>Redis: HINCRBY online_users_count {username} +1
        WS->>Redis: ZREM presence:offline_queue {username}
        note over WS, Redis: Debounce canceled! No offline flapping broadcasted
    end

    opt Expiration After 5 Seconds (User truly disconnected)
        Scheduler->>Redis: ZRANGEBYSCORE presence:offline_queue 0 {now}
        Scheduler->>Redis: Check online_users_count {username}
        alt count <= 0
            Scheduler->>DB: UPDATE users SET is_online = false WHERE username = ?
            Scheduler->>Redis: ZREM online_users {username}
            Scheduler->>Friends: Broadcast User Offline notification
        end
        Scheduler->>Redis: ZREM presence:offline_queue {username}
    end
```

1. **Distributed Tracking**:
   - Tab counts are tracked in Redis Hash `online_users_count`.
   - When a session disconnects and the remaining count is $\le 0$, the username is scheduled in the Redis Sorted Set `presence:offline_queue` with a score of `currentTimeMillis + 5000`.
2. **Reconnection Cancellation**:
   - If a new `CONNECT` event occurs for the user while in the queue, `WebSocketListener` removes the user from `presence:offline_queue` immediately with `ZREM`.
3. **Clustered Cleanup & Zombie Eviction**:
   - `SessionCleanupScheduler` runs periodically, querying `presence:offline_queue` for records where `score <= now`.
   - If `online_users_count` remains $\le 0$, it marks `is_online = false` in PostgreSQL, purges the user from `online_users`, and broadcasts an offline presence event to friends.
   - **Heartbeat & Zombie Session Cleanup**: Clients update their timestamp in Redis `online_users` at most once every 60 seconds (`UserHeartbeatScheduler`). Every 3 minutes, `SessionCleanupScheduler.cleanupZombieSessions()` purges stale entries whose last heartbeat exceeds the zombie threshold, recovering cleanly from abrupt server node crashes or network partition events.

### Trade-offs
- **Advantages**: Eliminates presence flapping across tab switches and page refreshes; fully cluster-safe because state resides in Redis Sorted Sets; recovers automatically from ungraceful backend node failures.
- **Disadvantages**: Offline status propagation is intentionally delayed by 5 seconds when a user closes their browser window.

---

## ADR-07: Redis Cuckoo Filter for Sub-Millisecond Credential Preflight & Anti-Enumeration

### Context
During authentication and user registration:
- Attackers frequently probe endpoints with millions of non-existent usernames and emails to brute-force accounts or enumerate valid users.
- Querying PostgreSQL on every invalid login or registration request exhausts database connection pool threads and drives disk I/O.
- Standard Bloom Filters do not support item deletion, making them unsuitable when users update their registered email addresses or delete accounts.

### Decision
Deploy **Redis Cuckoo Filters** via Redis Stack commands (`CF.EXISTS`, `CF.ADD`, `CF.DEL`):
1. **Filter Keys**:
   - `filter:usernames`: Holds all registered usernames.
   - `filter:emails`: Holds all registered email addresses.
2. **Preflight Authentication Guard**:
   - During `login`, `AuthenticationServiceImpl` invokes `cuckooFilterService.exists("filter:usernames", username)`.
   - If the filter returns `false`, the username is guaranteed not to exist (zero false negatives). The request is rejected immediately with HTTP 401 (`AuthenticationFailedException`) without executing a query against PostgreSQL (avoiding 404 to prevent user enumeration attacks).
3. **Registration Availability Preflight**:
   - During `register`, the filter checks username and email presence in memory before executing database validation.
4. **Dynamic Mutation Support**:
   - When users complete account verification, items are added via `CF.ADD`.
   - When users update their email (`UserServiceImpl`), the old email is removed via `CF.DEL` and the new email is inserted via `CF.ADD`.
   - When an account is deleted (`UserServiceImpl.deleteUser()`), old credentials are removed from the Cuckoo Filter (`filter:emails` on soft-delete; both `filter:usernames` and `filter:emails` on hard-delete).

### Trade-offs
- **Advantages**: In-memory sub-millisecond rejection of invalid credentials; protects relational database connection pool from credential stuffing attacks; supports element deletion.
- **Disadvantages**: Requires Redis Stack with the RedisBloom module enabled; filter capacity must be sized appropriately to keep false positive rates below 1%.

---

## ADR-08: Watermark-Based Read Receipts with MongoDB `$max` Upsert & Real-Time Fanout

### Context
In high-volume chat conversations, marking messages as read by issuing an `UPDATE` on every individual message document causes severe write amplification. When a user opens a conversation with 50 unread messages, updating 50 individual documents creates locking overhead and heavy disk I/O.

### Decision
Implement a **Watermark-Based Read Receipt Architecture**:
1. **Single Read Watermark Document**:
   - Instead of updating individual messages, each user maintains a single read receipt record per conversation in the `read_receipts` collection.
   - Document ID: `{conversationId}:{username}`.
   - Fields: `conversationId`, `username`, `lastReadTimestamp`.
2. **Monotonic Watermark Upsert**:
   - When a user reads a conversation, the backend executes an atomic MongoDB upsert:
     ```javascript
     Query: { _id: "alice_bob:bob" }
     Update: {
       $max: { lastReadTimestamp: ISODate("...") },
       $setOnInsert: { conversationId: "alice_bob", username: "bob" }
     }
     ```
   - Using `$max` guarantees that out-of-order client requests never regress the read watermark.
3. **Cache Invalidation & Real-Time Fanout**:
   - Writes the latest watermark to Redis key `read_receipt:{convId}:{username}` with a 7-day TTL.
   - Evicts cached unread counts from `unread_counts:{username}`.
   - Publishes a `ReadReceiptResponse` domain event to the `message-update` Kafka topic.
   - `UpdateMessageConsumer` processes the event and delivers a real-time read receipt notification to the message sender via `/user/queue/notifications`.

### Trade-offs
- **Advantages**: Compresses read status tracking into a single $O(1)$ atomic upsert per read event regardless of how many messages were consumed; eliminates bulk document updates in MongoDB; guarantees monotonicity.
- **Disadvantages**: Determining whether an older individual message was read requires comparing its timestamp against the user's read watermark (`message.timestamp <= receipt.lastReadTimestamp`).
