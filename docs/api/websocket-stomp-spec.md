# WebSocket & STOMP Protocol Specification

This document specifies the real-time full-duplex communication interface built upon the **STOMP (Simple Text Oriented Messaging Protocol) over WebSocket** architecture within ChatWeb.

---

## 1. Connection Handshake & Authentication

The messaging gateway exposes a standardized WebSocket endpoint with transparent **SockJS fallback** support for restrictive proxies and legacy browsers.

- **WebSocket URLs**:
  - Direct / Local Development: `ws://localhost/ws` (or SockJS HTTP fallback: `http://localhost/ws`)
  - Reverse Proxy (Production / Staging): `wss://<domain>/ws`
- **Authentication Lifecycle**:
  The system authenticates clients during the STOMP protocol lifecycle:
  1. **STOMP Header Authentication**: The HTTP WebSocket upgrade passes through unconditionally (`JwtHandshakeInterceptor.beforeHandshake()` returns `true`), and authentication is performed strictly at the STOMP `CONNECT` frame via the `Authorization` header:
     ```stomp
     CONNECT
     accept-version:1.2,1.1,1.0
     heart-beat:10000,10000
     Authorization:Bearer <access_token>
     Accept-Language:en-US
     \0
     ```
     *(Note: `WebSocketConfig.java` retains legacy dead fallback code checking `jwt_token_cookie` in session attributes if the header is absent, but in normal flow authentication is exclusively via the STOMP header).*

### Handshake & Channel Interceptor Security Checks
Implemented in `WebSocketConfig.java` / `ChannelInterceptor`:
- **Redis Token Blacklist**: Verifies the token has not been revoked (`blacklist:<token>`).
- **Token Version Enforcement (CONNECT & SEND Frames)**:
  - During `CONNECT`: Extracts claim `v` from the JWT and compares it against the user's current `token_version` in PostgreSQL, storing `tokenVersion` in session attribute `WS_TOKEN_VERSION_ATTR`.
  - During `SEND`: On every inbound `StompCommand.SEND`, `refreshAuthenticationIfSendCommand()` reloads `UserDetails` and verifies `sessionTokenVersion` matches current `tokenVersion`. If mismatched, it immediately throws `4012` (`TOKEN_INVALID`), closing the socket.
- **Online Presence Timestamp Updates**:
  - `WebSocketConfig.updateOnlineUsers()` updates the user's timestamp score in the Redis Sorted Set `online_users` on active STOMP frames, throttled to at most once per 60 seconds per user via `lastOnlineTimestampMap`.
- **Custom Authentication Error Classification (`4011` / `4012`)**:
  - **`4011` (`TOKEN_EXPIRED`)**: Dispatched when the JWT Access Token has expired (`ExpiredJwtException`).
  - **`4012` (`TOKEN_INVALID`)**: Dispatched when the token signature is invalid, malformed, blacklisted, or has an outdated `token_version`.
  - **Client handling (`useChatSocket.js`)**: Both codes are treated as auth errors. The client pauses reconnects, attempts a silent token refresh via `/api/auth/refresh-token` (server-side 15-second grace window `rt_grace:<token>` tolerates concurrent refreshes), updates STOMP `connectHeaders`, and reactivates the connection. If the refresh fails, `apiClient.js` fires the global session-expired event (`chatweb:session-expired`) and the user must sign in again.
- **Locale Resolution**: Configures localized socket responses based on the client's `Accept-Language` header.

---

## 2. Destination Prefix Conventions

Spring Boot WebSocket message broker partitions destination paths into three distinct scopes:

| Prefix | Type | Description |
| :--- | :--- | :--- |
| **`/app`** | Application Destination | Targets Spring `@MessageMapping` controller endpoints for business logic processing. |
| **`/topic`** | Broadcast Broker | One-to-many public Pub/Sub channels delivered to all subscribed online clients. |
| **`/user` / `/queue`** | Point-to-Point Broker | One-to-one private queues addressed to specific authenticated usernames. |

---

## 3. Inbound Endpoints (Client $\rightarrow$ Server)

### 3.1. Send Private Message (1-to-1 Chat & Typing Indicator)
- **STOMP Destination**: `/app/chat/sendPrivateMessage`
- **Authorization**: Authenticated user. Sender and recipient must have an `ACCEPTED` friendship record.
- **Request Payload (`ChatMessageRequest`)**:

```json
{
  "localId": "b1f8b417-742a-43cf-bb15-090c2a7df641",
  "recipient": "bob_smith",
  "content": "Hello Bob, are we still meeting today?",
  "contentType": "TEXT",
  "messageType": "CHAT",
  "color": "#3B82F6",
  "replyToId": "65e52a8c1f938b29c8e1a123",
  "fileUrl": null,
  "fileName": null,
  "fileSize": null
}
```

#### Field Specifications:
- `localId` (*String, Optional*): Client-generated UUID v4 (`@Size(max = 255)`) used for backend deduplication (`SETNX ws:dedup:{sender}:{localId}` with TTL 300s). If omitted or empty, backend skips deduplication checks.
- `recipient` (*String, Required*): Username of the intended recipient.
- `content` (*String, Optional*): Text content. Required when `contentType == 'TEXT'`.
- `contentType` (*Enum*): `TEXT`, `IMAGE`, `VIDEO`, `FILE`.
- `messageType` (*Enum*):
  - `CHAT`: Standard chat message.
  - `TYPING`: Transient typing indicator event (bypasses Kafka and MongoDB persistence).
- `color` (*String, Optional*): UI bubble accent color hex code.
- `replyToId` (*String, Optional*): MongoDB `_id` of a quoted parent message.
- `fileUrl` (*String, Optional*): Direct Cloudinary CDN URL for media payloads.
- `fileName` / `fileSize` (*Optional*): Metadata for attachments.

#### Typing Indicator Protocol:
When a user begins or stops typing, the client dispatches a lightweight frame with `messageType: TYPING` and JSON formatted `content`:
```json
{
  "recipient": "bob_smith",
  "content": "__CHATWEB_TYPING__:{\"active\":true}",
  "messageType": "TYPING"
}
```
Setting `active: false` signals that typing has ceased. The backend routes this transient payload directly to the recipient's session without publishing to Kafka or persisting to MongoDB.

#### Inbound STOMP Rate Limiting:
Protected by atomic Redis sliding window rate limiting in `ChatServiceImpl`:
- **`ws_chat_send`**: 30 requests/minute per authenticated user for `CHAT` messages.
- **`ws_chat_typing`**: 60 requests/minute per authenticated user for `TYPING` events.
Violations return an `ErrorSocketResponse` to `/user/queue/errors` with code `429` / `RATE_LIMITED`.

---

### 3.2. Broadcast System Announcement
- **STOMP Destination**: `/app/chat/sendMessageSystem`
- **Authorization**: Administrative users with authority `@PreAuthorize("hasAuthority('ADMIN_SEND-MESSAGE')")`.
- **Request Payload (`MessageSystemRequest`)**:

```json
{
  "content": "Scheduled server maintenance will take place tonight at 02:00 UTC.",
  "survivalTime": 86400
}
```

- `survivalTime` (*Long, Optional*): Lifetime of the announcement in seconds. If provided, the backend computes `expiresAt = now + survivalTime`, allowing MongoDB TTL index to automatically purge the document upon expiration. If omitted (`null`), `expiresAt` remains `null` and the announcement will not expire.

---

### 3.3. Send World Chat Message
- **STOMP Destination**: `/app/chat/sendWorldChat`
- **Authorization**: `@PreAuthorize("hasAnyAuthority('USER_SEND_WORLD_CHAT', 'ADMIN_SEND-MESSAGE')")`
- **Request Payload (`WorldChatRequest`)**:

```json
{
  "content": "Xin chào mọi người trên kênh thế giới!"
}
```

#### Field Specifications & Constraints:
- `content` (*String, Required*): World chat text (`@NotBlank`, `@Size(max = 500)`).
- **Processing & Rate Limiting**:
  - Protected by Redis rate limiter **`ws_chat_world`**: strictly **1 message / 15 seconds** per user.
  - Persisted to MongoDB `system_message` collection with `type = WORLD_CHAT` and a 24-hour expiration (`expiresAt = now + 24 hours`).
  - Published to Kafka topic `chat-system-messages` and broadcast to all connected clients via `/topic/public`.

---

### 3.4. Edit, revoke and react (same flow as new chat messages)

`ChatController` receives a separate, existing request DTO for each command and forwards it to
`ChatService`. Its three methods return `void`. Business validation, cache updates, publishing,
and `CompletableFuture` callbacks are handled in `ChatServiceImpl`.
New messages and these three actions use `whenCompleteAsync(..., taskExecutor)` to run
Kafka result handling on the existing worker pool. Controllers do not wait for the future.
These three mutations are WebSocket-only; their former HTTP endpoints have been removed.

| Destination | Request DTO | Fields | Rate limit per user |
| --- | --- | --- | --- |
| `/app/chat/editMessage` | `EditMessageRequest` | `messageId`, `recipient`, `newContent`, optional `requestId` | 20/min |
| `/app/chat/revokeMessage` | `RevokeMessageRequest` | `messageId`, `recipient` | 20/min |
| `/app/chat/reactToMessage` | `ReactionRequest` | `messageId`, `recipient`; `reactionType` is nullable | 30/min |

Edit request:

```json
{
  "messageId": "65e52a8c1f938b29c8e1a123",
  "recipient": "bob_smith",
  "newContent": "Updated text",
  "requestId": "704d9bc2-a8f0-49ba-b7d7-b97a43767dff"
}
```

Revoke request:

```json
{
  "messageId": "65e52a8c1f938b29c8e1a123",
  "recipient": "bob_smith"
}
```

React request (`reactionType: null` removes the actor's reaction):

```json
{
  "messageId": "65e52a8c1f938b29c8e1a123",
  "recipient": "bob_smith",
  "reactionType": "HEART"
}
```

Both participants subscribe to `/user/queue/notifications` for successful message updates and to
`/user/queue/errors` for failures. The service does not send a separate success acknowledgment.
`ChatConsumer` sends the existing `SocketNotificationResponse<ChatMessageResponse>` to both the actor
and the other participant:

```json
{
  "type": "EDIT_MESSAGE",
  "relatedUsername": "alice_smith",
  "message": "Message edited",
  "requestId": "704d9bc2-a8f0-49ba-b7d7-b97a43767dff",
  "data": {
    "id": "65e52a8c1f938b29c8e1a123",
    "sender": "alice_smith",
    "recipient": "bob_smith",
    "content": "Updated text",
    "edited": true
  }
}
```

The update type is `EDIT_MESSAGE`, `REVOKE_MESSAGE`, or `REACT_MESSAGE`. User destinations deliver to
all of the user's connected sessions. Edit and revoke events are transient updates without a database
notification. Removing a reaction also sends an update without creating a notification, including when
other users' reactions remain in the message's reactions map.

`ChatConsumer` and `DatabaseWriteBehindConsumer` consume the same Kafka topic using separate groups.
They run independently: `ChatConsumer` sends the update to both participants immediately, while
`DatabaseWriteBehindConsumer` persists the message's reaction map in MongoDB. No reaction notification
is created in PostgreSQL, and there is no internal event or wait for a notification ID. Message mutation
updates have no notification ID, including when an older queued record still carries one.

Reaction updates do not add an item to the frontend notification list or increment its unread badge.
Previously stored reaction notifications remain readable through the notification API; this change
stops creating new records and does not delete historical data.

If publishing fails, the service invalidates the conversation's Redis message cache and uses
`WebSocketErrorHandler`. Business validation and permission errors are thrown with the original request
and handled by `@MessageExceptionHandler`. Rate-limit errors follow new chat messages: `request` is null.
Asynchronous producer errors are handled on `taskExecutor` and include the original request.

A successful WebSocket update confirms that the push consumer processed the event. Message mutation
updates do not confirm MongoDB persistence because the push and persistence consumer groups run independently.

#### Frontend lifecycle

`ChatPage` connects `useConversationMessages` to `useChatRealtime`, `useMessageActions`, and
`useChatSocket`. Each action sends its own request DTO to the destination above. There are no HTTP
mutation calls and no separate success-ACK subscription.

- `useChatSocket` returning `true` means the frame was published locally. It does not complete the UI action.
- `useMessageActions` keeps at most one pending action per message and conversation in this browser tab.
  Its promise completes when the consumer update matches the action type, `data.id`, actor
  (`relatedUsername`), participants, and the edit's `requestId` or the requested reaction or revocation.
  The notification carries the saved text, which can contain words masked by moderation. For older edit
  notifications without `requestId`, the client uses the returned text to match the pending request.
- The editor and revoke dialog stay pending until confirmation. A scoped rejection leaves the edit draft
  available. Reactions update optimistically; on a definite rejection only the current user's reaction
  is restored, preserving newer content and other users' reactions.
- Consumer notifications apply confirmed message state and quoted-message updates in `useChatRealtime`.
  Awaiting UI handlers only finish their pending state; they do not reapply an older snapshot over a
  newer notification.
- Scoped `/user/queue/errors` payloads reject the matching action. An error without `request` cannot be
  assigned to a specific command: pending actions become unconfirmed, are reconciled by reading
  `GET /api/messages/{id}`, and share one error toast. An unrelated outgoing chat message is not deleted.
- The confirmation timeout is 30 seconds. Timeout, connection loss, or transport exceptions also mark
  the outcome as unconfirmed and read the affected message again. A newer consumer update takes
  precedence over an in-flight reconciliation read. A failed read leaves the result unconfirmed.
- Commands are not automatically resent after timeout or reconnect. Late consumer updates still apply.
  Reconnect also refreshes the selected conversation through the existing history API. Reads reflect
  the state available at that time; they are not a MongoDB persistence acknowledgment.
- Switching conversations keeps results attached to the original recipient. Account changes and
  unmount cancel pending promises silently. Cached quoted messages follow edits and revocations,
  including clearing revoked attachments and reactions.

The protocol has no client-generated mutation ID. Matching uses the request fields and resulting
state; identical actions from another tab cannot be distinguished. History, search, read receipts,
individual-message reads, and media uploads continue to use HTTP.

#### Verification

Run from `chatweb_fe`:

```sh
npm test
npm run lint
npm run build
```

Focused WebSocket mutation coverage:

```sh
npm test -- src/hooks/__tests__/useChatSocket.test.js src/hooks/__tests__/useMessageActions.test.js src/hooks/__tests__/messageActionsIntegration.test.js src/hooks/__tests__/useConversationMessages.test.js src/hooks/__tests__/useNotifications.test.js
```

The integration tests run the real message, realtime, and notification hooks with mocked STOMP transport
and HTTP reads. They verify the three DTOs, consumer confirmation, reaction removal, scoped/unscoped
errors, late updates, conversation switching, quoted content, and absence of new notification badges.
The action-hook tests also cover disconnects, timeout, duplicate sends, and cancellation. These tests
do not connect to a running Kafka cluster.

For a live check, run the backend with Kafka, Redis, and MongoDB, then sign in as two accepted friends:

| Scenario | Expected result |
| --- | --- |
| Edit, revoke, add/change/remove reaction | The Network panel shows the corresponding STOMP SEND; both clients receive the consumer update; no HTTP mutation request is sent. |
| Revoke a message with an attachment or quoted reply | The message and cached quote lose content, attachments, and reactions on both clients. |
| Trigger an edit/revoke permission error | One error toast appears; the editor draft or revoke dialog remains available. |
| Exceed the mutation rate limit while another chat send is pending | The mutation leaves pending state, reads its message, and shows one error; it does not guess which outgoing chat to delete. |
| Disconnect while awaiting confirmation, then reconnect | The result is unconfirmed, there is no automatic resend, and the conversation is refreshed; a late update still applies. |
| React while watching the notification bell | The chat reaction changes without adding a notification row, unread badge, or notification sound. |

With a test environment's persistence consumer paused, a push can arrive before MongoDB changes.
Resume that consumer and verify eventual persistence separately; receiving the push alone does not
prove the database write succeeded.

---

## 4. Outbound Destinations (Server $\rightarrow$ Client)

### 4.1. Private Messages & Delivery Acknowledgment (ACK)
- **Client Subscription**: `/user/queue/messages`
- **Payload Model (`ChatMessageResponse`)**:

```json
{
  "id": "65e52b121f938b29c8e1a456",
  "localId": "b1f8b417-742a-43cf-bb15-090c2a7df641",
  "conversationId": "alice_bob",
  "sender": "alice_smith",
  "recipient": "bob_smith",
  "content": "Hello Bob, are we still meeting today?",
  "contentType": "TEXT",
  "messageType": "CHAT",
  "color": "#3B82F6",
  "replyToId": null,
  "fileUrl": null,
  "fileName": null,
  "fileSize": null,
  "timestamp": "2026-09-18T15:30:00.120Z",
  "status": "SENT",
  "isEdited": false,
  "isDeleted": false,
  "isReacted": false,
  "reactions": null
}
```

*Delivery Semantics*:
- When User A sends a message, User B receives this payload to display the message.
- User A also receives this payload via their personal queue containing the matching `localId` and assigned MongoDB `id`, serving as an instant delivery acknowledgment (ACK).

---

### 4.2. User Notifications (Complete 13-Type Catalog)
- **Client Subscription**: `/user/queue/notifications`
- **Payload Model (`SocketNotificationResponse<T>`)**:

```json
{
  "id": 105,
  "notificationId": 105,
  "type": "FRIEND_REQUEST",
  "relatedUsername": "charlie_brown",
  "message": "charlie_brown sent you a friend request",
  "data": null
}
```

The system dispatches 13 distinct notification types (`NotificationsType.java`) across friendship, presence, message mutations, and read receipts.

> [!NOTE]
> **PostgreSQL Persistence vs Ephemeral Real-Time Events**:
> New PostgreSQL notification records are created for `FRIEND_REQUEST` and `FRIEND_ACCEPTED`.
> `EDIT_MESSAGE`, `REVOKE_MESSAGE`, and `REACT_MESSAGE` are transient WebSocket updates carrying the
> updated message in `data`, with no notification ID. Historical reaction notifications remain readable.

| Notification Type | Target Destination | Description & Payload Contents |
| :--- | :--- | :--- |
| `REQUEST_SENT_SUCCESS` | Requester queue | Confirmation dispatched to sender upon successfully creating an outgoing friend invitation (`data: null`). |
| `YOU_ACCEPTED` | Acceptor queue | Confirmation dispatched to the user who accepted a friend request (`data: null`). |
| `FRIEND_REQUEST` | Addressee queue | Real-time alert dispatched to the recipient of a new friend invitation (`data: null`, persisted in DB). |
| `FRIEND_ACCEPTED` | Requester queue | Dispatched to original requester when their friend invitation is accepted (`data: null`, persisted in DB). |
| `UNFRIENDED` | Ex-friend queue | Alert dispatched to the other party when a friendship is terminated (`data: null`). |
| `REQUEST_CANCELLED` | Addressee queue | Alert dispatched when a pending friend invitation is retracted by the requester (`data: null`). |
| `REQUEST_REJECTED` | Requester queue | Alert dispatched when a friend invitation is declined by the addressee (`data: null`). |
| `USER_ONLINE` | Mutual friends | Dispatched immediately upon WebSocket connection handshake to mutual accepted friends (`relatedUsername: "alice"`, `data: null`). |
| `USER_OFFLINE` | Mutual friends | Dispatched after the 5-second debounce window expires in `SessionCleanupScheduler` when all user sessions disconnect (`data: null`). |
| `EDIT_MESSAGE` | Both chat participants | Updated `ChatMessageResponse` in `data`; `data.id` identifies the message. Outer notification identifiers are omitted/null. |
| `REVOKE_MESSAGE` | Both chat participants | Updated message with `deleted: true` and its message ID in `data`. Outer notification identifiers are omitted/null. |
| `REACT_MESSAGE` | Both chat participants | Updated message and reaction map after adding, changing, or removing a reaction. Transient; no notification is stored. |
| `STATUS_MESSAGE` | Original sender | Dispatched upon atomic read receipt watermark upsert. Carries `data: { conversationId, reader, sender, readTimestamp }` (`id: null`). |

#### Sample Payloads:

1. **Read Receipt Watermark (`STATUS_MESSAGE`)**:
```json
{
  "id": null,
  "notificationId": null,
  "type": "STATUS_MESSAGE",
  "relatedUsername": "bob_smith",
  "message": "Message status updated",
  "data": {
    "conversationId": "alice_bob",
    "reader": "bob_smith",
    "sender": "alice_smith",
    "readTimestamp": "2026-09-18T15:32:10.500Z"
  }
}
```

2. **Presence Status (`USER_ONLINE` / `USER_OFFLINE`)**:
```json
{
  "id": null,
  "notificationId": null,
  "type": "USER_ONLINE",
  "relatedUsername": "bob_smith",
  "message": "User is online",
  "data": null
}
```

3. **Message Mutation (`EDIT_MESSAGE` / `REVOKE_MESSAGE` / `REACT_MESSAGE`)**:
```json
{
  "type": "REACT_MESSAGE",
  "relatedUsername": "bob_smith",
  "message": "has reacted to a message",
  "data": {
    "id": "65e52b121f938b29c8e1a456",
    "conversationId": "alice_bob",
    "sender": "alice_smith",
    "recipient": "bob_smith",
    "content": "See you tomorrow!",
    "contentType": "TEXT",
    "messageType": "CHAT",
    "timestamp": "2026-09-18T15:30:00.000Z",
    "edited": false,
    "deleted": false,
    "reacted": true,
    "reactions": { "bob_smith": "HEART" }
  }
}
```

---

### 4.3. Global Public Announcements & World Chat
- **Client Subscription**: `/topic/public`
- **Payload Model (`MessageSystemResponse`)**:

```json
{
  "id": "65e52c901f938b29c8e1a789",
  "sender": "admin_system",
  "type": "ANNOUNCEMENT",
  "content": "Scheduled server maintenance will take place tonight at 02:00 UTC.",
  "timestamp": "2026-09-18T15:00:00.000Z"
}
```

*(For world chat messages sent via `/app/chat/sendWorldChat`, `sender` contains the username and `type` is `"WORLD_CHAT"`).*

---

### 4.4. Targeted WebSocket Error Alerts
- **Client Subscription**: `/user/queue/errors`
- Delivers real-time business and validation errors specifically directed to the offending client session.

---

## 5. Standardized Error Handling (`ErrorSocketResponse`)

ChatWeb distinguishes between two tiers of WebSocket errors:

1. **Protocol-Level STOMP `ERROR` Frames**:
   - Generated during `CONNECT` handshake or inbound frame pre-filtering by `StompSubProtocolErrorHandler` in `WebSocketConfig.java`.
   - Closes the WebSocket connection when authentication or critical framing fails.
   - Standard Codes:
     - `4011` (`TOKEN_EXPIRED`): Expired JWT token. Triggers silent refresh via `/api/auth/refresh-token` in `useChatSocket.js`.
     - `4012` (`TOKEN_INVALID`): Invalid signature, blacklisted token, or `token_version` mismatch (from `refreshAuthenticationIfSendCommand()`). Triggers refresh attempt; prompts login on failure.
     - `400` (`STOMP_ERROR`): Malformed frame or missing headers.

2. **Application Error Frames Dispatched to `/user/queue/errors`**:
   - Handled without terminating the underlying TCP/STOMP connection by `WebSocketErrorHandler` (`@MessageExceptionHandler`).
   - Mapped directly to application `ErrorCode`:
     - `400`: `INVALID_INPUT`, `BAD_FORMAT`, `INVALID_DATA`, `CONSTRAINT_VIOLATION`, `ILLEGAL_ARGUMENT`, `ILLEGAL_STATE`
     - `401`: `UNAUTHORIZED`
     - `403`: `ACCESS_FORBIDDEN`, `ACCESS_DENIED`
     - `404`: `RESOURCE_NOT_FOUND`
     - `409`: `RESOURCE_CONFLICT`
     - `429`: `RATE_LIMITED` (`ws_chat_send` > 30/min, `ws_chat_typing` > 60/min, `ws_chat_world` > 1/15s)
     - `500`: `INTERNAL_SERVER_ERROR`
     - `503`: `SYSTEM_OVERLOAD`

```json
{
  "code": 400,
  "errorCode": "STOMP_ERROR",
  "message": "Users must have an accepted friendship before exchanging private messages.",
  "request": null
}
```

### Standard WebSocket Error Codes Catalog:

| Code | Error Code | Trigger Condition & Client Action |
| :--- | :--- | :--- |
| `400` | `STOMP_ERROR` / `BAD_FORMAT` | Validation failure, constraint violation, or business violation (e.g. messaging non-friend). Handled via UI toast notification. |
| `401` | `UNAUTHORIZED` | Unauthorized action attempted over an active connection. |
| `403` | `ACCESS_FORBIDDEN` | Missing required authority (e.g. non-admin attempting `/app/chat/sendMessageSystem`). |
| `404` | `RESOURCE_NOT_FOUND` | Referenced entity not found (e.g. recipient not found). |
| `409` | `RESOURCE_CONFLICT` | Conflict condition in message state. |
| `429` | `RATE_LIMITED` | Inbound STOMP rate limit exceeded (`ws_chat_send` > 30/min, `ws_chat_typing` > 60/min, or `ws_chat_world` > 1/15s). Handled by toast and backoff. |
| `4011` | `TOKEN_EXPIRED` | Expired JWT token in STOMP session. Client (`useChatSocket.js`) attempts a silent refresh via `/api/auth/refresh-token` and reconnects; on refresh failure the session-expired flow is triggered. |
| `4012` | `TOKEN_INVALID` | Invalid token signature, blacklisted token, or `token_version` mismatch. Client handling is identical to `4011`. |
| `500` | `INTERNAL_SERVER_ERROR` | Unexpected backend runtime exception. |
| `503` | `SYSTEM_OVERLOAD` | Server capacity overload or downstream service outage. |
