# Agent Platform Architecture (Backend + Frontend)

> Unified architecture for the whole system — React frontend (`frontend-ui/`) +
> Spring Boot backend (`backend-agent/`). This document combines and supersedes the
> separate component docs for day-to-day reference; the detailed guides remain:
> [backend architecture](../backend-agent/documentation/architecture.md) ·
> [Gmail MCP guide](../backend-agent/documentation/gmail-mcp.md) ·
> [frontend architecture](../frontend-ui/documentation/architecture.md) ·
> [design blueprint](../agent-design.md) · [README](../README.md)

**Status:** Phase 1 (core streaming chat) implemented, plus Gmail MCP tool use
(search/read/draft/label/etc. via Google's hosted MCP server). Planner, predefined
workflows, News/Yahoo MCP servers, and HITL approvals from the blueprint are
**reserved for later phases** — their event types exist, their logic does not yet.

---

## 1. Overview & Design Principles

Agent Platform is a streaming AI chat application: the user types a prompt in a
React UI, the backend streams the LLM's answer back token-by-token over
Server-Sent Events (SSE), persists the conversation so it can be reloaded, and —
when Gmail is connected — lets the model call Gmail tools mid-turn while every
tool invocation is surfaced live in the UI.

Principles shaping the current implementation:

1. **Typed events, not raw strings.** Every SSE frame is an `AgentEvent`
   (`STEP_STATUS` / `TOKEN` / `TOOL_CALL` / `TOOL_RESULT` / `DONE` / `ERROR`),
   so the UI renders progress, tool activity, and text from one contract.
2. **Degrade, don't fail.** Gmail is optional: a missing token or an MCP outage
   degrades a turn to a plain-text answer plus a `STEP_STATUS(UNAVAILABLE)`
   warning. Chat and server startup never depend on Gmail.
3. **Reactive shell, isolated blocking IO.** WebFlux/Netty handles HTTP, but all
   blocking JDBC work is pushed onto `Schedulers.boundedElastic()` (see §5.4).
4. **Split persistence authority.** Conversation *metadata* (titles/order) lives
   in browser `localStorage`; conversation *content* lives server-side in the DB.
5. **No secrets in the UI.** Token state is exposed only as a boolean/status DTO;
   OAuth tokens never leave the backend (see §10).

---

## 2. Repository Layout

```text
agent-platform/
├── documentation/
│   └── architecture.md          # ← this document (unified)
├── agent-design.md              # Blueprint: planner, workflows, MCP roadmap (Phases 2–4)
├── docker-compose.yml           # PostgreSQL 17 (agent_db) for local dev
├── backend-agent/               # Spring Boot 4.2 + Spring AI 2.1 + WebFlux (port 8080)
│   ├── pom.xml
│   ├── documentation/           # architecture.md, gmail-mcp.md (detail)
│   └── src/main/java/com/pirates/
│       ├── BackendAgentApplication.java
│       ├── api/                 # ChatController + dto/ (AgentEvent, ChatRequest, ChatMessageDto)
│       ├── service/             # ChatService (stream orchestration)
│       ├── memory/              # ChatMemoryConfig (ChatClient + SessionAdvisors)
│       ├── config/              # CorsConfig
│       └── gmail/               # Gmail MCP + OAuth subsystem (12 classes, §5.5)
└── frontend-ui/                 # React 19 + TypeScript + Vite + Tailwind (port 5173)
    ├── package.json  vite.config.ts  tailwind.config.js  tsconfig.json
    ├── documentation/           # architecture.md (detail)
    └── src/
        ├── main.tsx             # createRoot + StrictMode entry
        ├── App.tsx              # Orchestrator: all state, SSE handling, layout
        ├── types/chat.ts        # TS mirror of the backend contract
        ├── api/chatClient.ts    # REST + POST-SSE client (fetch/ReadableStream)
        └── components/          # Sidebar, MessageBubble, StatusPill
```

---

## 3. System Context

```mermaid
flowchart LR
    User["User (browser)"]
    subgraph FE["frontend-ui — Vite :5173"]
        React["React App<br/>App.tsx + components"]
        LS[("localStorage<br/>conversation metadata")]
    end
    subgraph BE["backend-agent — Spring WebFlux :8080"]
        API["ChatController + GmailOAuthController"]
        Svc["ChatService"]
        CC["ChatClient + SessionAdvisors"]
        GmailPkg["com.pirates.gmail<br/>OAuth · tokens · MCP auth filter"]
    end
    PG[("PostgreSQL :5432<br/>AI_SESSION* · gmail_oauth_token<br/>(or H2 `local` profile)")]
    Gemini["Google GenAI<br/>Gemini API (streaming)"]
    GMCP["Gmail MCP Server<br/>gmailmcp.googleapis.com/mcp/v1<br/>(Streamable HTTP + OAuth2)"]
    Google["Google OAuth2<br/>accounts.google.com"]

    User --> React
    React <--> LS
    React -->|"POST /api/chat/stream (SSE)<br/>GET/DELETE conversations<br/>GET/DELETE /api/oauth/gmail/*"| API
    API --> Svc --> CC
    CC -->|"system + last-N history + prompt"| Gemini
    CC <-->|"load / persist turns"| PG
    Svc -->|"per-turn tool resolution"| GmailPkg
    GmailPkg <-->|"tokens (JDBC, optional AES-GCM)"| PG
    GmailPkg -->|"MCP tools/list + calls<br/>(Bearer, refresh+retry on 401)"| GMCP
    GmailPkg <-->|"authorize / code exchange / refresh"| Google
    API -.->|"browser redirect ?gmail=connected"| React
```

Local-dev networking: Vite proxies `/api/*` → `http://localhost:8080`
(`changeOrigin: true`, [vite.config.ts](../frontend-ui/vite.config.ts)), so the
browser only talks to `:5173`. `CorsConfig` additionally allows
`localhost:5173`/`127.0.0.1:5173` for decoupled deployments.

---

## 4. Technology Stacks

### 4.1 Backend (`backend-agent/`, [pom.xml](../backend-agent/pom.xml))

| Layer | Technology | Notes |
| --- | --- | --- |
| Runtime | Java 21, virtual threads enabled | `spring.threads.virtual.enabled=true` |
| Framework | Spring Boot `4.2.0`, `spring-boot-starter-webflux` | Non-blocking Netty runtime; SSE via `Flux<ServerSentEvent<…>>` |
| AI | Spring AI `2.1.0` (`spring-ai-starter-model-google-genai`) | Gemini Developer API, default model `gemini-2.5-flash`, temp `0.7` |
| MCP client | `spring-ai-starter-mcp-client-webflux` | Remote Gmail MCP, Streamable HTTP, **deferred handshake** (`initialized=false`) |
| Memory | `spring-ai-starter-model-session-jdbc` + `spring-ai-session-advisor` | `SessionService` (JDBC) + `SessionAdvisors`, last-N windowing |
| Persistence | PostgreSQL 17 (default) / H2 (`local` profile) | `spring-boot-starter-jdbc`; auto-creates `AI_SESSION`, `AI_SESSION_EVENT` |
| Ops/validation | `spring-boot-starter-validation`, `-actuator` | `@Valid` DTOs; `/actuator/health`, `/actuator/info` only |
| Tests | `spring-boot-starter-test`, `reactor-test` | `StepVerifier` for reactive streams |

### 4.2 Frontend (`frontend-ui/`, [package.json](../frontend-ui/package.json))

| Layer | Technology | Notes |
| --- | --- | --- |
| UI | React `^19` + `react-dom`, TypeScript `~5.7` (`strict`) | SPA, no router/state library |
| Build/dev | Vite `^6` (`@vitejs/plugin-react`), port `5173` | `/api` proxy to `:8080`; scripts: `dev`, `build` (`tsc -b && vite build`), `preview` |
| Styling | Tailwind CSS `^3.4` + PostCSS/Autoprefixer | Warm yellow/stone theme (current `App.tsx`) |
| Icons/markdown | `lucide-react`; `react-markdown` + `remark-gfm` | Assistant messages render Markdown; user/errors render plain text |
| Transport | Fetch API + `ReadableStream` + `TextDecoder` | Custom POST-SSE parser — browser `EventSource` is GET-only (§6.3) |

### 4.3 Infrastructure

| Piece | Detail |
| --- | --- |
| Database (dev) | `docker-compose.yml`: `postgres:17-alpine`, db/user/pass `agent_db`/`agent`/`agent`, `:5432`, volume `agent_pg_data`, healthcheck |
| Zero-Docker dev | Backend `local` profile: in-memory H2 (`MODE=PostgreSQL`), H2 console enabled |
| External services | Gemini API (`GEMINI_API_KEY`), Gmail MCP + Google OAuth (optional, §5.5) |

---

## 5. Backend Architecture

### 5.1 Component & Package Map

```mermaid
flowchart TD
    subgraph Web["WebFlux layer"]
        CORS["CorsConfig<br/>/api/** GET·POST·DELETE·OPTIONS"]
        Ctrl["ChatController<br/>/api/chat/*"]
        OAuth["GmailOAuthController<br/>/api/oauth/gmail/*"]
    end
    subgraph Svc["Service layer"]
        CS["ChatService<br/>resolve ID · stream · Gmail prep · history"]
    end
    subgraph AI["Spring AI layer"]
        Mem["ChatMemoryConfig<br/>ChatClient bean + system prompt"]
        Sess["SessionAdvisors / SessionService (JDBC)"]
    end
    subgraph Gmail["com.pirates.gmail"]
        Props["GmailProperties (app.gmail.*)"]
        Tok["GmailTokenService + GoogleTokenClient"]
        Repo["GmailTokenRepository + TokenCipher"]
        Filt["GmailAuthFilter (Bearer/refresh)"]
        CB["ToolEventEmittingCallback<br/>+ ToolSchemaSanitizer"]
    end
    Ctrl --> CS
    CS -->|"prompt().stream()"| Mem
    Mem --> Sess
    CS -->|"resolve tools per turn"| Tok
    CS --> CB
```

| Class | Responsibility |
| --- | --- |
| `BackendAgentApplication` | `@SpringBootApplication` entry point |
| `config/CorsConfig` | CORS for `/api/**` from `app.cors.allowed-origins` (default `http://localhost:5173`, `http://127.0.0.1:5173`), max-age 3600 |
| `api/ChatController` | `POST /stream` (SSE), `GET …/messages`, `DELETE …/{id}`; wraps each `AgentEvent` with `ServerSentEvent.event(type.name())` |
| `api/dto/*` | `ChatRequest` (`@NotBlank message`), `AgentEvent` (typed SSE payload + factories, tool payloads truncated to 2000 chars), `ChatMessageDto` (`{role, content}`) |
| `service/ChatService` | Conversation-ID resolution, stream composition, per-turn Gmail resolution (§5.3), history read/delete |
| `memory/ChatMemoryConfig` | Singleton `ChatClient`: default system prompt (incl. “never claim an email action without a tool result”) + `SessionAdvisors` with `EventFilter.lastN(app.chat.max-memory-messages=20)` |
| `gmail/*` | OAuth flow, token lifecycle/storage/encryption, MCP transport auth, tool-event emission — §5.5 |

### 5.2 HTTP API (backend-owned)

| Endpoint | Returns | Used by |
| --- | --- | --- |
| `POST /api/chat/stream` | `text/event-stream` of `AgentEvent` JSON | `chatClient.streamChat` |
| `GET /api/chat/conversations/{id}/messages` | `[{role, content}]` | history load on conversation switch |
| `DELETE /api/chat/conversations/{id}` | `204 No Content` | sidebar delete |
| `GET /api/oauth/gmail/authorize` | `303` → Google consent (sets `state` cookie) | “Connect Gmail” link |
| `GET /api/oauth/gmail/callback` | `303` → UI `?gmail=connected` (or error) | Google redirect |
| `GET /api/oauth/gmail/status` | `TokenStatus` (never tokens, §7.3) | header badge |
| `DELETE /api/oauth/gmail/disconnect` | `204` | badge trash button |
| `GET /actuator/health`, `/actuator/info` | health/info | ops only (not exposed in UI) |

Full request/response shapes: §7.

### 5.3 Chat Stream Composition (`ChatService.streamChat`)

Per turn, in strict order (`Flux.concatWith`):

1. `STEP_STATUS(RUNNING)` — “Generating response…” (emitted immediately).
2. **Gmail preparation** (`Flux.defer`, subscription-time): if enabled+connected,
   list MCP tools (lazy handshake on first use), wrap each callback in
   `ToolEventEmittingCallback`, emit `STEP_STATUS(READY, tools=[…])`; otherwise
   emit `STEP_STATUS(UNAVAILABLE, reason)` and continue tool-less (§5.5).
3. **Merged stream** (`Flux.merge`): token stream
   (`chatClient.prompt().user(msg).advisors(session).tools(…).stream().content()`,
   empty chunks filtered) interleaved with tool events pushed into a unicast
   `Sinks.Many` by the callbacks as the model invokes tools. The sink completes
   when the model stream terminates (`doFinally`).
4. `STEP_STATUS(DONE)` → `DONE`.

Errors anywhere in the LLM/memory path are caught by `onErrorResume` and turned
into `STEP_STATUS(FAILED)` + `ERROR` events (stream completes cleanly — the
client never sees an abrupt drop). Conversation IDs: client-supplied non-blank
ID is trimmed and reused; otherwise a random UUID is generated and returned in
every event from the first frame on.

### 5.4 Reactive Rules

- **Never block Netty threads.** `streamChat`, `getHistory`
  (`Mono.fromCallable`) and `clearHistory` (`Mono.fromRunnable`) all run
  `subscribeOn(Schedulers.boundedElastic())` because `SessionService`/
  `SessionAdvisors` do synchronous JDBC.
- **Defer construction** (`Flux.defer` for the LLM call and Gmail prep) so
  nothing runs until subscription, guaranteeing the `boundedElastic` affinity.
- History read: `sessionService.getMessages(id)` → `ChatMessageDto(role, text)`;
  delete: `sessionService.delete(id)` → `Mono<Void>`.

### 5.5 Gmail MCP Subsystem (`com.pirates.gmail`)

Operator detail: [gmail-mcp.md](../backend-agent/documentation/gmail-mcp.md).
Summary of the moving parts:

| Class | Role |
| --- | --- |
| `GmailMcpConfig` | Customizes the auto-configured MCP client: installs `GmailAuthFilter`, disables connect-on-startup, sets 10s init / 30s request timeouts, declines form elicitations (sensitive-action confirmations fail safely until the Phase-4 approval UI) |
| `GmailAuthFilter` | Per-request Bearer injection; proactive refresh; one forced refresh + retry on `401` |
| `GmailTokenService` / `GoogleTokenClient` / `WebClientGoogleTokenClient` | Token resolution order: stored DB token → `GMAIL_REFRESH_TOKEN` → `GMAIL_ACCESS_TOKEN`; proactive refresh (60s skew); `TokenStatus` DTO for the UI |
| `GmailTokenRepository` / `StoredGmailToken` / `TokenCipher` | `gmail_oauth_token` table (singleton row, single-account model); optional AES-GCM at rest via `GMAIL_TOKEN_ENCRYPTION_KEY` (plain otherwise — warning logged) |
| `GmailOAuthController` | Authorization-code flow with HttpOnly `state` cookie (10 min); redirect URI = configured `app.gmail.oauth.redirect-uri` or derived from the request; logged + exposed via `/status` for `redirect_uri_mismatch` debugging |
| `ToolEventEmittingCallback` / `ToolSchemaSanitizer` | Wraps each MCP callback: emits `TOOL_CALL`/`TOOL_RESULT` to the turn's sink; inlines JSON-Schema `$defs`/`$ref` that Gemini's converter rejects |
| `GmailProperties` (`app.gmail.*`) | `enabled`, `server-url`, `oauth.{client-id, client-secret, redirect-uri, success-redirect-uri, scopes}`, env token shortcuts, encryption key |

Key properties of the integration:

- **No startup dependency:** `spring.ai.mcp.client.initialized=false` defers the
  handshake to the first chat turn; failures degrade per §5.3 step 2.
- **Single-account:** no app user accounts yet — one Gmail account per deployment.
- **Scopes decide tools:** defaults request `gmail.readonly` + `gmail.compose` +
  `gmail.modify`; the served tool set (search/read/drafts/labels/send/…) follows
  the granted scopes. To run read-only, drop `compose`/`modify` and re-consent.
- **Honesty guardrail:** the system prompt forbids claiming an email action
  without a confirming tool result. Error summaries sent to the UI are truncated
  to one ≤200-char line (MCP transport errors can embed huge payloads).

### 5.6 Persistence (backend)

| Store | Contents | Lifecycle |
| --- | --- | --- |
| `AI_SESSION` / `AI_SESSION_EVENT` (Spring AI JDBC session) | Conversation turns per `conversationId` | Auto-created (`initialize-schema=always`); read last-N (default 20) per turn, appended by `SessionAdvisors`; deleted via history-delete endpoint |
| `gmail_oauth_token` | Stored Gmail access/refresh token + expiry/scope (singleton row) | Written by OAuth callback; refreshed proactively; deleted on disconnect |

Defaults favor local dev (Postgres via `POSTGRES_*` env, or H2 `local` profile).
Switch `initialize-schema` to `never` + Flyway/Liquibase for production.

---

## 6. Frontend Architecture

### 6.1 Structure & Component Map

```mermaid
flowchart TD
    Main["main.tsx<br/>createRoot + StrictMode"] --> App["App.tsx<br/>single orchestrator"]
    App -->|"conversations, activeId<br/>onSelect/onNewChat/onDelete"| Sidebar["Sidebar.tsx"]
    App -->|"stepStatus"| Pill["StatusPill.tsx"]
    App -->|"message"| Bubble["MessageBubble.tsx"]
    App -->|streamChat / fetch* / delete* / Gmail status| Client["api/chatClient.ts"]
    App <--> LS[("localStorage<br/>agent_platform_conversations_v1")]
```

| File | Responsibility |
| --- | --- |
| `src/main.tsx` | Mounts `<App/>` in `#root` under `StrictMode`; imports Tailwind CSS |
| `src/App.tsx` | **All** state & effects: conversation list, active ID, messages, draft input, streaming flags, `stepStatus`, `toolActivity[]`, `gmailStatus`, abort/auto-scroll refs; SSE event → state translation (`onEvent`); two-pane layout (sidebar + header/messages/footer) incl. Gmail badge and tool-activity pills |
| `src/components/Sidebar.tsx` | Branding, **New Chat**, conversation list (active highlight, hover-only delete with `stopPropagation`) |
| `src/components/StatusPill.tsx` | Header status badge; `null` when idle; icon+colour per `RUNNING/DONE/READY/UNAVAILABLE/FAILED` |
| `src/components/MessageBubble.tsx` | User right (plain, `whitespace-pre-wrap`) vs assistant left (Markdown via `react-markdown`+`remark-gfm` with custom element styling); error variant; blinking caret while streaming |
| `src/api/chatClient.ts` | `streamChat` (POST SSE, §6.3), `fetchConversationMessages`, `deleteConversation`, `fetchGmailStatus`, `disconnectGmail` |
| `src/types/chat.ts` | TS mirror of §7 contract (`AgentEvent`, `ChatMessage`, `ConversationMeta`, `StepStatusState`, `ToolActivity`, `GmailStatus`) |

There is deliberately no router, store, or data-fetching library: `App` is the
container, children are presentational (props in, callbacks out).

### 6.2 State & Persistence (frontend)

| State | Where | Notes |
| --- | --- | --- |
| `conversations: ConversationMeta[]` | React state ↔ `localStorage` (`agent_platform_conversations_v1`) | Loaded synchronously on mount (fallback: one fresh conversation); saved on every change |
| `activeId` | React state | Init `conversations[0].id`; switching aborts any stream and reloads history |
| `messages: ChatMessage[]` | React state (hydrated from backend) | Filtered to `user`/`assistant` roles; IDs `` `${activeId}-${idx}` `` on load, `crypto.randomUUID()` for optimistic send |
| `input`, `isStreaming`, `isLoadingHistory`, `stepStatus`, `toolActivity`, `gmailStatus` | React state | `stepStatus`/`toolActivity` reset on conversation switch/new chat/send |
| `abortControllerRef`, `bottomRef` | `useRef` | In-flight `AbortController` (no re-renders); auto-scroll anchor on `messages`/`toolActivity` change |

### 6.3 Transport: POST SSE over Fetch (not `EventSource`)

`EventSource` only supports GET, but `/api/chat/stream` needs a POST JSON body.
`chatClient.streamChat` therefore uses `fetch` + `response.body.getReader()` +
`TextDecoder`: it normalizes `\r\n`, splits the buffer on `\n\n` frames, joins
`data:` lines, `JSON.parse`s each into `AgentEvent`, and calls `onEvent`.
Non-JSON frames (keepalives) are ignored; the reader lock is always released.
Non-OK responses throw with the body text.

### 6.4 Rendering & Interaction Details

- **Send:** Enter (not Shift+Enter) or Send button; guards on blank input /
  already-streaming. Optimistic user bubble + empty streaming assistant bubble;
  title auto-set from the first prompt (40 chars) if still “New conversation”.
- **Event mapping (`onEvent`):** `STEP_STATUS`→pill; `TOOL_CALL`→append running
  `ToolActivity` + friendly pill label (e.g. `search_threads`→“Searching Gmail”,
  `gmail_`-prefix stripped, unknown names title-cased); `TOOL_RESULT`→flip the
  latest matching running pill to `SUCCESS`/`FAILED` (tooltip = truncated detail);
  `TOKEN`→append to assistant content; `ERROR`→error-styled bubble (keeps any
  tokens already received); `DONE`→clear streaming caret.
- **Stop/abort:** Stop button, new-chat, conversation switch, or deleting the
  active conversation all abort via `abortControllerRef` → `AbortError` path
  (“Generation stopped”, content preserved or `[Cancelled]`).
- **Gmail badge:** on mount `fetchGmailStatus()` sets “Connect Gmail” (link to
  `/api/oauth/gmail/authorize`) or “Gmail connected” + disconnect (trash).
  A `?gmail=connected` return from the OAuth callback is stripped from the URL.
- **History loading race guard:** the `[activeId]` effect uses a `cancelled`
  flag so stale responses can't overwrite the newly selected conversation.

---

## 7. Shared Contract (Backend ↔ Frontend)

This is the single seam between the two components. Java record:
[`AgentEvent.java`](../backend-agent/src/main/java/com/pirates/api/dto/AgentEvent.java);
TS mirror: [`chat.ts`](../frontend-ui/src/types/chat.ts).

### 7.1 `AgentEvent` — SSE payload (JSON in every `data:` frame)

```jsonc
{
  "type": "TOKEN",                 // EventType / AgentEventType
  "conversationId": "uuid",        // resolved server-side; stable for the whole turn
  "content": "text chunk",         // meaning depends on type (table below)
  "metadata": { /* per-type, see below */ },
  "timestamp": "2026-…Z"           // Instant
}
```

The SSE `event:` header equals `type`; the frontend parses `data:` only.

| `type` | `content` | `metadata` | Frontend effect |
| --- | --- | --- | --- |
| `STEP_STATUS` | Human label (“Generating response…”, “Gmail tools ready (N tools)”, failure reason…) | `{status: RUNNING\|DONE\|FAILED\|READY\|UNAVAILABLE}` (+`tools:[names]` when `READY`) | `StatusPill` |
| `TOKEN` | Non-empty LLM text chunk | `{}` | Append to assistant bubble (Markdown) |
| `TOOL_CALL` | Truncated (≤2000 ch) JSON arguments | `{toolName, status:"RUNNING"}` | Running tool pill + status label |
| `TOOL_RESULT` | Truncated result or error | `{toolName, status:"SUCCESS"\|"FAILED"}` | Settle the matching pill |
| `DONE` | `""` | `{}` | End streaming caret |
| `ERROR` | Exception message | `{}` | Error bubble (preserves partial tokens) |
| `PLAN_CREATED` | — reserved (Phase 2) | — | Declared in both enums; unhandled in UI |
| `APPROVAL_REQUIRED` | — reserved (Phase 4 HITL) | — | Declared in both enums; unhandled in UI |

Turn ordering guarantee: `STEP_STATUS(RUNNING)` → optional Gmail
`STEP_STATUS(READY|UNAVAILABLE)` → interleaved `TOOL_*`/`TOKEN` → on success
`STEP_STATUS(DONE)` + `DONE`, on failure `STEP_STATUS(FAILED)` + `ERROR`.

### 7.2 REST DTOs

| DTO | Shape | Direction |
| --- | --- | --- |
| `ChatRequest` | `{conversationId?: string, message: string /*@NotBlank*/}` | FE → BE (`POST /stream`) |
| `ChatMessageDto` / `StoredMessageDto` | `{role: string, content: string}` | BE history → FE (FE keeps `user`/`assistant` only) |
| `GmailStatus` / `TokenStatus` | `{connected, hasRefreshToken, expiresAt, source: DATABASE\|ENV_REFRESH_TOKEN\|ENV_ACCESS_TOKEN\|NONE, redirectUri?, oauthConfigured?, scope?}` | BE → FE badge (**never contains tokens**) |

### 7.3 ID & Ownership Rules

- `conversationId` is generated client-side (`crypto.randomUUID()`) for sidebar
  entries and echoed by the server; the server also generates one if blank.
- Conversation **list/titles/order**: frontend-owned (`localStorage`).
  Conversation **messages**: backend-owned (DB), fetched per `activeId`.
  Deletion is best-effort both sides (FE ignores DELETE errors so local cleanup
  always completes; a fresh conversation is created if the last one is deleted).

> Note: older per-component docs predate `TOOL_CALL`/`TOOL_RESULT` in the
> frontend types; the table above reflects the current code in both repos.

---

## 8. End-to-End Flows

### 8.1 Streaming Chat Turn (with optional Gmail tools)

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant App as App.tsx
    participant Client as chatClient.streamChat
    participant Ctrl as ChatController
    participant Svc as ChatService
    participant CC as ChatClient+SessionAdvisors
    participant DB as SessionService/JDBC
    participant LLM as Gemini
    participant MCP as Gmail MCP (optional)

    User->>App: type + Send/Enter
    App->>App: optimistic bubbles, isStreaming=true, pill "Connecting..."
    App->>Client: streamChat({conversationId, message, signal, onEvent})
    Client->>Ctrl: POST /api/chat/stream
    Ctrl->>Svc: resolveConversationId + streamChat (boundedElastic)
    Svc-->>Client: STEP_STATUS RUNNING "Generating response..."
    Svc->>Svc: resolveGmailTools() — token check, tools/list (first turn)
    alt Gmail ready
        Svc-->>Client: STEP_STATUS READY "Gmail tools ready (N tools)"
    else unavailable/disabled
        Svc-->>Client: STEP_STATUS UNAVAILABLE (reason) — continue tool-less
    end
    Svc->>CC: prompt+system+last-N history, tools attached
    CC->>DB: load last N events
    CC->>LLM: streaming completion
    loop model/internal tool loops
        LLM->>CC: tool call (if any)
        CC->>MCP: ToolEventEmittingCallback → TOOL_CALL event → App pill
        MCP-->>CC: result → TOOL_RESULT event → App pill settles
        LLM-->>CC: text chunks
        CC-->>Client: TOKEN events → App appends Markdown
    end
    CC->>DB: persist user+assistant turns
    Svc-->>Client: STEP_STATUS DONE → DONE
    App->>App: finally: isStreaming=false, clear abort ref
```

### 8.2 History Load / Switch / Delete

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant App as App (activeId effect)
    participant Client as chatClient
    participant BE as Backend
    User->>App: select conversation (aborts stream if any)
    App->>Client: fetchConversationMessages(activeId)
    Client->>BE: GET /api/chat/conversations/{id}/messages
    BE-->>Client: [{role, content}] (any failure → FE shows [])
    App->>App: filter user/assistant, map to ChatMessage[]
    Note over User,App: Delete: DELETE …/{id} (errors swallowed) → remove from localStorage list →<br/>switch activeId or create fresh conversation if none remain
```

### 8.3 Gmail Connect (OAuth) & Disconnect

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant FE as React header badge
    participant BE as GmailOAuthController
    participant G as Google OAuth2
    participant FE2 as GmailAuthFilter/MCP
    User->>FE: click "Connect Gmail"
    FE->>BE: GET /api/oauth/gmail/authorize (via Vite proxy)
    BE-->>FE: 303 → accounts.google.com…?access_type=offline&prompt=consent&state=… (+HttpOnly state cookie)
    User->>G: consent screen (scopes per §5.5)
    G->>BE: GET /api/oauth/gmail/callback?code&state
    BE->>BE: verify state cookie, exchange code, store tokens (DB, optional AES-GCM)
    BE-->>FE: 303 → http://localhost:5173/?gmail=connected
    FE->>FE: GET /api/oauth/gmail/status → badge "Gmail connected"; strip ?gmail=…
    User->>FE: (optional) trash icon → DELETE /api/oauth/gmail/disconnect → badge flips back
```

### 8.4 Abort Paths

Stop button · New Chat · switch conversation · delete active conversation —
all call `abortControllerRef.current?.abort()`, cancelling the `fetch`/
`ReadableStream` and landing in `App`'s `AbortError` branch.

---

## 9. Configuration & Running Locally

```bash
# 1) PostgreSQL (optional — or use the `local` H2 profile below)
docker compose up -d                                   # :5432 agent_db/agent/agent

# 2) Backend (:8080)
cd backend-agent
export GEMINI_API_KEY=…                                # required
mvn spring-boot:run                                    # default: PostgreSQL
# mvn spring-boot:run -Dspring-boot.run.profiles=local # zero-Docker H2
mvn test

# 3) Frontend (:5173, proxies /api → :8080)
cd frontend-ui && npm install && npm run dev
```

Key configuration (all via env; see `application.properties` / `GmailProperties`):

| Env var | Purpose | Default |
| --- | --- | --- |
| `GEMINI_API_KEY`, `GEMINI_MODEL` | Gemini API key / model | `gemini-2.5-flash` |
| `POSTGRES_HOST/PORT/DB/USER/PASSWORD` | JDBC datasource | `localhost:5432/agent_db/agent/agent` |
| `app.chat.max-memory-messages` | History window per turn | `20` |
| `app.cors.allowed-origins` | Browser origins allowed directly (non-proxy) | `localhost:5173`, `127.0.0.1:5173` |
| `GMAIL_MCP_ENABLED` | Master switch (Gmail MCP + `app.gmail.enabled`) | `true` |
| `GMAIL_OAUTH_CLIENT_ID/SECRET`, `GMAIL_OAUTH_REDIRECT_URI`, `GMAIL_OAUTH_SUCCESS_REDIRECT` | OAuth client + exact redirect URIs | local-dev defaults (`:8080` callback, `:5173/?gmail=connected`) |
| `GMAIL_TOKEN_ENCRYPTION_KEY` | Base64 32-byte AES-GCM key for stored tokens | unset = plain storage (+log warning) |
| `GMAIL_ACCESS_TOKEN` / `GMAIL_REFRESH_TOKEN` | Dev shortcuts (prefer OAuth flow; access tokens expire ~1h) | unset |
| `GMAIL_MCP_SERVER_URL` / `GMAIL_MCP_BASE_URL`+`ENDPOINT` | Override Gmail MCP endpoint | `https://gmailmcp.googleapis.com/mcp/v1` |
| `APP_LOG_LEVEL` | Level for `com.pirates.*` (never logs tokens/codes/contents) | `INFO` |

> ⚠️ Keep real credentials in env/secret management only — do not commit them
> (including as property defaults). Rotate any key that has ever been committed.

---

## 10. Security & Safety Notes

- **Tokens stay server-side:** `/status` exposes only booleans/source/expiry; the
  Bearer token is injected by `GmailAuthFilter` per MCP request.
- **Encrypted at rest (optional):** `TokenCipher` (AES-GCM) when
  `GMAIL_TOKEN_ENCRYPTION_KEY` is set; otherwise rely on DB encryption.
- **OAuth hardening:** HttpOnly, `SameSite=Lax` state cookie (10 min), exact
  redirect-URI matching (Google rejects anything else), consent forced
  (`prompt=consent`, `access_type=offline`) to obtain a refresh token.
- **Sensitive MCP actions fail closed:** form elicitations (e.g. send
  confirmations) are declined until the Phase-4 `APPROVAL_REQUIRED` UI exists;
  granted scopes are the real capability boundary — prefer least-privilege.
- **Single-account limitation:** no per-user accounts/authn yet — one connected
  Gmail account per deployment, and the chat API itself is unauthenticated.
  Do not expose this build publicly without adding auth.
- **Payload hygiene:** tool args/results truncated (2000 chars) on the wire;
  UI error summaries truncated to one ≤200-char line; logs never contain token
  values, codes, or message/tool contents.

---

## 11. Error Handling & Resilience (both sides)

| Failure | Backend behavior | Frontend behavior |
| --- | --- | --- |
| LLM/memory error mid-stream | `onErrorResume` → `STEP_STATUS(FAILED)` + `ERROR`, clean completion | Error bubble (partial tokens kept), pill `FAILED` |
| Gmail not connected / MCP down / token rejected | `STEP_STATUS(UNAVAILABLE)` (≤200-char reason), plain-text turn continues | Amber pill; chat proceeds |
| HTTP error on stream start | — (non-2xx) | Throws body text → “Stream error” bubble |
| User abort | Stream cancelled by client disconnect | “Generation stopped”, content or `[Cancelled]` kept |
| History fetch failure | — | `messages=[]` (e.g. brand-new conversation) |
| Delete failure | — | Swallowed; local state still cleaned up |
| Gmail status fetch failure | — | Badge falls back to “Connect Gmail” |

---

## 12. Testing

| Side | Command | Coverage (current) |
| --- | --- | --- |
| Backend | `cd backend-agent && mvn test` | `ChatControllerTest`, `ChatServiceTest` (`StepVerifier`: ordering, error→event, completion); Gmail: `GmailOAuthControllerTest`, `GmailTokenServiceTest`, `GmailAuthFilterTest`, `TokenCipherTest`, `ToolSchemaSanitizerTest`, `ToolEventEmittingCallbackTest` |
| Frontend | `npm run build` (`tsc -b && vite build`) | Type-check + production build; no unit-test runner configured yet |

---

## 13. Current Scope vs. Roadmap (`agent-design.md`)

| Phase (blueprint) | State |
| --- | --- |
| **1 — Core chat + streaming UI** (WebFlux SSE, `ChatClient`, JDBC memory, React UI) | ✅ Implemented (this doc's §5–§8 minus Gmail) |
| Gmail MCP read/write tools + OAuth + live tool pills | ✅ Implemented (§5.5) — blueprint's Phase-3 mail leg, via Google-hosted MCP instead of self-hosted servers |
| **2 — News MCP + Planner** (`PLAN_CREATED`, `ExecutionPlanner`, step checklist) | ⏳ Reserved: enum values exist, no planner/news code |
| **3 (rest) — Yahoo MCP, Morning Briefing workflow** | ⏳ Not implemented |
| **4 — Email workflows + HITL** (`APPROVAL_REQUIRED`, `POST /api/approvals/{id}/confirm`, evaluator loop) | ⏳ Reserved: elicitations currently declined (§10) |

Extension points are deliberately in place: handle `PLAN_CREATED` /
`APPROVAL_REQUIRED` in `App.tsx`'s `onEvent`, extend `MessageBubble` for
`system`/`tool` roles, and add planner/workflow packages under
`com.pirates.planner` / `com.pirates.workflow` without changing the SSE transport.

---

## 14. Related Documents

- [README](../README.md) — quick-start
- [Backend architecture (detail)](../backend-agent/documentation/architecture.md) — reactive internals, per-class notes
- [Gmail MCP guide](../backend-agent/documentation/gmail-mcp.md) — Google Cloud setup, scopes, troubleshooting
- [Frontend architecture (detail)](../frontend-ui/documentation/architecture.md) — state machine & flows (note §7.3 caveat)
- [Design blueprint](../agent-design.md) — target architecture & phase plan
