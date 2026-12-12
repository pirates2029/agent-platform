# Backend Agent Architecture

`backend-agent` is a reactive Spring Boot 4.2 + Spring AI 2.1 backend service that exposes Server-Sent Events (SSE) chat streaming and conversation history management backed by Google GenAI (Gemini) and JDBC-persisted session memory.

---

## 1. System Architecture

### Technology Stack

| Layer | Technology | Notes |
| --- | --- | --- |
| Runtime | Java 21 | Virtual threads enabled (`spring.threads.virtual.enabled: true`) |
| Framework | Spring Boot `4.2.0` (`spring-boot-starter-webflux`) | Non-blocking Netty HTTP runtime |
| AI Integration | Spring AI `2.1.0` (`spring-ai-starter-model-google-genai`) | Google Gemini Developer API (`gemini-2.5-flash` default) |
| MCP Client | Spring AI `2.1.0` (`spring-ai-starter-mcp-client-webflux`) | Remote Gmail MCP server (`https://gmailmcp.googleapis.com/mcp/v1`, Streamable HTTP + OAuth 2.0); see [gmail-mcp.md](gmail-mcp.md) |
| Session Memory | `spring-ai-starter-model-session-jdbc` + `spring-ai-session-advisor` | JDBC-backed `SessionService` + `SessionAdvisors` |
| Persistence | PostgreSQL (default) / H2 (`local` profile) | Auto-creates `AI_SESSION` and `AI_SESSION_EVENT` schemas |
| Validation & Ops | `spring-boot-starter-validation`, `spring-boot-starter-actuator` | DTO validation + `/actuator/health`, `/actuator/info` |
| Testing | `spring-boot-starter-test`, `reactor-test` (`StepVerifier`) | Unit tests for controller and service reactive streams |

### Component Overview

```mermaid
flowchart TD
    Client["Frontend / HTTP Client"]

    subgraph WebFlux["WebFlux HTTP & Configuration Layer"]
        CORS["CorsConfig (/api/**)"]
        Ctrl["ChatController (/api/chat)"]
    end

    subgraph Service["Service Layer"]
        Svc["ChatService"]
    end

    subgraph AI["Spring AI & Memory Layer"]
        MemCfg["ChatMemoryConfig"]
        CC["ChatClient (Default System Prompt + SessionAdvisors)"]
        Sess["SessionService (JDBC)"]
    end

    subgraph External["External Services & Storage"]
        Gemini["Google GenAI (Gemini API)"]
        DB["PostgreSQL / H2 (AI_SESSION, AI_SESSION_EVENT)"]
    end

    Client -->|"REST / SSE"| CORS
    CORS --> Ctrl
    Ctrl -->|"Flux / Mono"| Svc
    MemCfg -->|"Builds bean"| CC
    Svc -->|"Prompts & streams"| CC
    Svc -->|"History read / delete"| Sess
    CC -->|"Reads last N & persists turns"| Sess
    CC -->|"Streaming chat completion"| Gemini
    Sess -->|"JDBC (boundedElastic)"| DB
```

### Package & File Breakdown

- [BackendAgentApplication.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/BackendAgentApplication.java): Standard `@SpringBootApplication` entry point.
- [CorsConfig.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/config/CorsConfig.java): Implements `WebFluxConfigurer` to allow `GET`, `POST`, `DELETE`, and `OPTIONS` on `/api/**` from configured origins (`app.cors.allowed-origins`, defaulting to `http://localhost:5173` and `http://127.0.0.1:5173`).
- [ChatController.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/api/ChatController.java): Exposes three endpoints under `/api/chat`:
  - `POST /api/chat/stream` (`text/event-stream`) -> `Flux<ServerSentEvent<AgentEvent>>`
  - `GET /api/chat/conversations/{conversationId}/messages` -> `Mono<List<ChatMessageDto>>`
  - `DELETE /api/chat/conversations/{conversationId}` (`204 No Content`) -> `Mono<Void>`
- **DTOs** ([src/main/java/com/pirates/api/dto](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/api/dto)):
  - [ChatRequest.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/api/dto/ChatRequest.java): Record with optional `conversationId` and `@NotBlank` `message`.
  - [AgentEvent.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/api/dto/AgentEvent.java): Typed SSE payload record (`type`, `conversationId`, `content`, `metadata`, `timestamp`) with factory methods `stepStatus`, `token`, `done`, and `error`.
  - [ChatMessageDto.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/api/dto/ChatMessageDto.java): Serializable `{role, content}` projection of Spring AI `Message` objects.
- [ChatService.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/service/ChatService.java): Orchestrates conversation ID resolution, SSE event stream construction (including per-turn Gmail tool resolution and `TOOL_CALL`/`TOOL_RESULT` merging via a unicast sink), error recovery, and reactive wrappers around `SessionService`.
- **Gmail MCP** ([src/main/java/com/pirates/gmail](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/gmail)): `GmailMcpConfig` (transport/sync-spec customizers), `GmailAuthFilter` (Bearer + 401 refresh-retry), `GmailTokenService` + `GoogleTokenClient`/`WebClientGoogleTokenClient` (token lifecycle), `GmailTokenRepository` + `StoredGmailToken` + `TokenCipher` (JDBC persistence, optional AES-GCM), `GmailOAuthController` (`/api/oauth/gmail/*`), `GmailProperties` (`app.gmail.*`), and `ToolEventEmittingCallback` (tool execution → SSE events). See [gmail-mcp.md](gmail-mcp.md).
- [ChatMemoryConfig.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/java/com/pirates/memory/ChatMemoryConfig.java): Configures the singleton `ChatClient` bean with a default system prompt and `SessionAdvisors` memory windowing (`EventFilter.lastN(maxMessages)`).
- **Configuration** ([application.properties](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/resources/application.properties), [application-local.properties](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/resources/application-local.properties)):
  - Default profile targets PostgreSQL (`POSTGRES_HOST`, `POSTGRES_PORT`, `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`) with `spring.ai.session.repository.jdbc.initialize-schema: always`.
  - `local` profile switches the datasource to an in-memory H2 database in PostgreSQL compatibility mode (`jdbc:h2:mem:agentdb;MODE=PostgreSQL;DB_CLOSE_DELAY=-1`) with the H2 console enabled.

---

## 2. Sequence Flow

### Streaming Chat Turn (`POST /api/chat/stream`)

```mermaid
sequenceDiagram
    autonumber
    participant Client as Client UI
    participant Ctrl as ChatController
    participant Svc as ChatService
    participant Elastic as Schedulers.boundedElastic
    participant CC as ChatClient + SessionAdvisors
    participant DB as SessionService / JDBC
    participant LLM as Google GenAI (Gemini)

    Client->>Ctrl: POST /api/chat/stream {conversationId, message}
    Ctrl->>Ctrl: Validate @Valid ChatRequest
    Ctrl->>Svc: resolveConversationId(request.conversationId())
    Svc-->>Ctrl: conversationId (existing or new UUID)
    Ctrl->>Svc: streamChat(conversationId, message)
    Ctrl-->>Client: Subscribe to Flux<ServerSentEvent<AgentEvent>>

    Svc->>Elastic: subscribeOn(Schedulers.boundedElastic())
    Elastic-->>Client: SSE event=STEP_STATUS {status: "RUNNING"}

    Elastic->>CC: Flux.defer -> prompt().user(message).advisors(session).stream().content()
    CC->>DB: Load last N messages (EventFilter.lastN)
    DB-->>CC: Conversation history
    CC->>LLM: Stream prompt (system + history + user message)

    loop Each non-empty chunk
        LLM-->>CC: Text chunk
        CC-->>Elastic: content token
        Elastic-->>Client: SSE event=TOKEN {content: token}
    end

    alt Stream succeeds
        LLM-->>CC: Stream complete
        CC->>DB: Persist user & assistant messages via SessionAdvisors
        Elastic-->>Client: SSE event=STEP_STATUS {status: "DONE"}
        Elastic-->>Client: SSE event=DONE {content: ""}
    else Error during memory or LLM call
        CC-->>Elastic: Error signal
        Elastic-->>Svc: onErrorResume(ex)
        Elastic-->>Client: SSE event=STEP_STATUS {status: "FAILED"}
        Elastic-->>Client: SSE event=ERROR {content: errorMessage}
    end
```

### Conversation History & Cleanup

```mermaid
sequenceDiagram
    autonumber
    participant Client as Client UI
    participant Ctrl as ChatController
    participant Svc as ChatService
    participant Elastic as Schedulers.boundedElastic
    participant DB as SessionService / JDBC

    rect rgb(240, 248, 255)
        Note over Client,DB: Fetch Conversation History
        Client->>Ctrl: GET /api/chat/conversations/{conversationId}/messages
        Ctrl->>Svc: getHistory(conversationId)
        Svc->>Elastic: Mono.fromCallable(...).subscribeOn(boundedElastic)
        Elastic->>DB: sessionService.getMessages(conversationId)
        DB-->>Elastic: List<Message>
        Elastic-->>Svc: Map to List<ChatMessageDto(role, content)>
        Svc-->>Client: 200 OK JSON array
    end

    rect rgb(255, 245, 245)
        Note over Client,DB: Clear Conversation History
        Client->>Ctrl: DELETE /api/chat/conversations/{conversationId}
        Ctrl->>Svc: clearHistory(conversationId)
        Svc->>Elastic: Mono.fromRunnable(...).subscribeOn(boundedElastic).then()
        Elastic->>DB: sessionService.delete(conversationId)
        DB-->>Elastic: Deleted
        Svc-->>Client: 204 No Content
    end
```

---

## 3. Chat Flow & Event Protocol

### 1. Conversation Identification
`ChatService.resolveConversationId(String requestedId)` trims non-blank client-provided IDs and generates a random UUID (`UUID.randomUUID().toString()`) when `conversationId` is `null` or blank. Every emitted `AgentEvent` carries this resolved `conversationId` so a client starting a fresh chat receives the generated ID in the very first SSE event.

### 2. Request Validation
`ChatController.streamChat` accepts a `ChatRequest` annotated with `@Valid`. `ChatRequest.message` is annotated with `@NotBlank(message = "Message must not be blank")`, rejecting empty payloads before hitting `ChatService`.

### 3. Prompt Assembly & Short-Term Memory
`ChatMemoryConfig` builds the application's default `ChatClient` bean with:
- A concise default system prompt (`DEFAULT_SYSTEM_PROMPT`).
- A default `SessionAdvisors` advisor configured with `EventFilter.lastN(maxMessages)`, where `maxMessages` comes from `app.chat.max-memory-messages` (default `20`).

For each turn, `ChatService.streamChat` attaches the conversation scope using `SessionAdvisors.session(conversationId)`. On execution, `SessionAdvisors` loads up to the last 20 stored events for that `conversationId` from `SessionService` (JDBC) and persists the new interaction back to `AI_SESSION` / `AI_SESSION_EVENT`.

### 4. SSE Event Contract (`AgentEvent`)
`ChatController.streamChat` wraps every `AgentEvent` emitted by `ChatService` into a Spring `ServerSentEvent<AgentEvent>`, setting the SSE `event:` header to `event.type().name()` and serializing the full `AgentEvent` record as JSON `data:`.

| `EventType` | Phase | `content` | `metadata` | Purpose |
| --- | --- | --- | --- | --- |
| `STEP_STATUS` | Phase 1 | Status label (`"Generating response..."`, `"Response complete"`, `"Generation failed"`) | `{"status": "RUNNING" \| "DONE" \| "FAILED"}` | Tracks turn lifecycle state in the UI |
| `STEP_STATUS` | Gmail MCP | `"Gmail tools ready (N tools)"` or an `UNAVAILABLE` reason | `{"status": "READY", "tools": [...]}` or `{"status": "UNAVAILABLE"}` | Gmail MCP readiness for the turn |
| `TOKEN` | Phase 1 | Non-empty text chunk | `{}` | Incremental LLM output token |
| `TOOL_CALL` | Gmail MCP | Truncated JSON arguments | `{"toolName": "...", "status": "RUNNING"}` | An MCP tool invocation started (e.g. `gmail_search_threads`) |
| `TOOL_RESULT` | Gmail MCP | Truncated tool result or error | `{"toolName": "...", "status": "SUCCESS" \| "FAILED"}` | An MCP tool invocation finished |
| `DONE` | Phase 1 | `""` | `{}` | Signals normal end of stream |
| `ERROR` | Phase 1 | Exception message (or `"Unexpected streaming error"`) | `{}` | Surfaces failures gracefully inside the SSE stream |
| `PLAN_CREATED` | Reserved (Phase 2) | — | — | Declared in `AgentEvent.EventType` for future planning support |
| `APPROVAL_REQUIRED` | Reserved (Phase 4) | — | — | Declared in `AgentEvent.EventType` for future human-in-the-loop gates |

### 5. History Inspection & Deletion
- **Read**: `ChatService.getHistory(conversationId)` calls `sessionService.getMessages(conversationId)` and transforms each Spring AI `Message` into `ChatMessageDto(message.getMessageType().getValue(), message.getText() != null ? message.getText() : "")`.
- **Delete**: `ChatService.clearHistory(conversationId)` calls `sessionService.delete(conversationId)` and returns `Mono<Void>` (HTTP `204 No Content`).

### 6. Gmail MCP Integration

The `com.pirates.gmail` package connects the assistant to Google's hosted Gmail MCP server (`https://gmailmcp.googleapis.com/mcp/v1`, Streamable HTTP). Full operator guide: [gmail-mcp.md](gmail-mcp.md).

- **Connection (declarative + customizers)**: `spring.ai.mcp.client.streamable-http.connections.gmail` in `application.properties`, customized by `GmailMcpConfig` — `McpClientCustomizer<WebClientStreamableHttpTransport.Builder>` installs `GmailAuthFilter` (per-request Bearer token, proactive refresh, one forced refresh + retry on 401) and disables connection-on-startup; `McpClientCustomizer<McpClient.SyncSpec>` sets 10s init / 30s request timeouts and declines form elicitations (sensitive-action confirmations fail safely until the Phase 4 approval UI). `spring.ai.mcp.client.initialized=false` defers the handshake to the first chat turn, so Gmail problems never block startup or plain chat.
- **OAuth lifecycle**: `GmailOAuthController` (`GET /api/oauth/gmail/authorize|callback|status`, `DELETE /api/oauth/gmail/disconnect`) runs the authorization-code flow with a `state` cookie; `GmailTokenService` resolves tokens (stored DB tokens → `GMAIL_REFRESH_TOKEN` → `GMAIL_ACCESS_TOKEN`), refreshes proactively (60s skew), and persists them via `GmailTokenRepository` (`gmail_oauth_token` table, singleton row), optionally AES-GCM encrypted by `TokenCipher` (`GMAIL_TOKEN_ENCRYPTION_KEY`).
- **Chat-stream integration**: per turn, `ChatService.resolveGmailTools` checks `GmailTokenService.isConnected()`, lists tools via the auto-configured `SyncMcpToolCallbackProvider` (triggering the lazy handshake), wraps each callback in `ToolEventEmittingCallback`, and attaches them with `.tools(...)` (Spring AI 2.x; the older `toolCallbacks(...)` overloads are deprecated-for-removal). Executions emit `TOOL_CALL`/`TOOL_RESULT` into a unicast `Sinks.Many` merged with the token stream. Any failure degrades to a `STEP_STATUS(UNAVAILABLE)` warning (message truncated to one ≤200-char line) and a plain-text answer.
- **Configuration**: `app.gmail.*` (`GmailProperties`) — `enabled` (`GMAIL_MCP_ENABLED`, default `true`, aligned with `spring.ai.mcp.client.enabled`), `server-url`, `oauth.{client-id,client-secret,redirect-uri,success-redirect-uri,scopes}`, env token shortcuts, encryption key.

---

## 4. Reactive Programming Aspects

### Non-Blocking WebFlux + Blocking JDBC Isolation
Because the HTTP layer runs on Spring WebFlux (Netty event-loop threads) while `SessionService` and `SessionAdvisors` perform synchronous JDBC calls against PostgreSQL/H2, blocking operations must never execute on Netty I/O threads.

`ChatService` isolates all blocking work onto Reactor's `Schedulers.boundedElastic()` thread pool:
- `streamChat`: Applies `.subscribeOn(Schedulers.boundedElastic())` to the composed `Flux<AgentEvent>`, ensuring `SessionAdvisors` JDBC lookups/writes and stream subscription run on `boundedElastic` worker threads.
- `getHistory`: Wraps `sessionService.getMessages(...)` in `Mono.fromCallable(...)` with `.subscribeOn(Schedulers.boundedElastic())`.
- `clearHistory`: Wraps `sessionService.delete(...)` in `Mono.fromRunnable(...)` with `.subscribeOn(Schedulers.boundedElastic()).then()`.

### Deferred Execution (`Flux.defer`, `Mono.fromCallable`, `Mono.fromRunnable`)
In `streamChat`, the LLM call is wrapped in `Flux.defer(() -> chatClient.prompt()...stream().content())` rather than invoked directly when building the `Flux`. This guarantees:
1. **Lazy execution**: Nothing runs until WebFlux subscribes to send the SSE response.
2. **Thread affinity**: Because `subscribeOn(Schedulers.boundedElastic())` operates upstream at subscription time, `Flux.defer` executes `chatClient.prompt()...` on a `boundedElastic` worker thread instead of the Netty thread that entered `ChatController`.

The same lazy pattern is used with `Mono.fromCallable` in `getHistory` and `Mono.fromRunnable` in `clearHistory`.

### Deterministic Stream Composition & Filtering
`streamChat` builds a deterministic sequence using `Flux.concatWith`:
1. `startStep` (`Flux.just(STEP_STATUS RUNNING)`) emits immediately before waiting on the LLM stream.
2. `tokenStream` filters out empty strings (`.filter(StringUtils::hasLength)`) and maps each chunk to `AgentEvent.token(...)`.
3. `completionEvents` (`Flux.just(STEP_STATUS DONE, DONE)`) only subscribes and emits after `tokenStream` completes normally.

Because `concatWith` subscribes sequentially, downstream clients are guaranteed strict ordering: `STEP_STATUS (RUNNING)` -> zero or more `TOKEN`s -> `STEP_STATUS (DONE)` -> `DONE`.

### Resilient Error Handling in SSE Streams
Instead of letting an exception terminate the HTTP response with an unhandled stream error (which can appear to SSE clients as an abrupt connection drop), `streamChat` attaches `.onErrorResume(ex -> ...)`:
- Logs the failure with `conversationId`.
- Emits a fallback `Flux.just(...)` containing `STEP_STATUS (FAILED)` and `ERROR` with the exception message, then completes the stream cleanly.

### Virtual Threads & Reactive Coexistence
[application.properties](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/main/resources/application.properties) sets `spring.threads.virtual.enabled: true` alongside WebFlux. Request handling remains reactive via Netty `Flux`/`Mono` pipelines, while `ChatService` explicitly governs thread boundaries for JDBC operations using `Schedulers.boundedElastic()`.

### Reactive Verification
Both [ChatControllerTest.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/test/java/com/pirates/api/ChatControllerTest.java) and [ChatServiceTest.java](file:///Users/pirates11/git-code/agent-platform/backend-agent/src/test/java/com/pirates/service/ChatServiceTest.java) verify publisher emissions, ordering, error-to-event translation, and completion signals using Reactor's `StepVerifier`.
