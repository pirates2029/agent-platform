# Frontend UI Architecture (`frontend-ui`)

This document describes the architecture, module structure, state model, API contracts, and step-by-step execution flows of the **Agent Platform `frontend-ui`** component (Phase 1 Core Streaming Chat).

---

## 1. High-Level Overview & Tech Stack

`frontend-ui` is a single-page React + TypeScript chat client designed to interact with a Spring WebFlux backend (`http://localhost:8080` in development) using Server-Sent Events (SSE) over `POST` and REST endpoints for conversation history and deletion.

### Core Technologies

| Layer | Technology / Library | Configuration / Version | Source |
| :--- | :--- | :--- | :--- |
| UI Framework | React (`react`, `react-dom`) | `^19.0.0` | [package.json](../package.json) |
| Language | TypeScript (`strict: true`, `ES2022`) | `~5.7.2` | [tsconfig.json](../tsconfig.json) |
| Bundler & Dev Server | Vite (`@vitejs/plugin-react`) | `^6.0.3` (port `5173`) | [vite.config.ts](../vite.config.ts) |
| Styling | Tailwind CSS + PostCSS + Autoprefixer | `^3.4.17` | [tailwind.config.js](../tailwind.config.js) |
| Icons | `lucide-react` | `^0.468.0` | [package.json](../package.json) |
| Transport | Fetch API + `ReadableStream` + `TextDecoder` | Native Browser APIs | [chatClient.ts](../src/api/chatClient.ts) |

---

## 2. Repository & Module Structure

```text
frontend-ui/
├── index.html                      # HTML shell, dark slate theme, mounts #root
├── package.json                    # Scripts (dev, build, preview) & dependencies
├── tsconfig.json                   # Strict TypeScript compiler options
├── vite.config.ts                  # Vite dev server (port 5173) + /api proxy to :8080
├── tailwind.config.js              # Tailwind content globs (./index.html, ./src/**/*.{ts,tsx})
├── postcss.config.js               # PostCSS plugins
└── src/
    ├── main.tsx                    # React 19 createRoot entry point with StrictMode
    ├── index.css                   # Tailwind base/components/utilities directives
    ├── App.tsx                     # Root orchestrator: state, side effects, SSE handling, layout
    ├── types/
    │   └── chat.ts                 # Shared TypeScript interfaces & union types
    ├── api/
    │   └── chatClient.ts           # HTTP REST + custom POST SSE stream client
    └── components/
        ├── Sidebar.tsx             # Conversation list, "New Chat", and delete actions
        ├── MessageBubble.tsx       # User/Assistant message rendering, cursor & error styling
        └── StatusPill.tsx          # Header execution status indicator (RUNNING/DONE/FAILED)
```

---

## 3. System Context & Component Architecture

### 3.1 System Context & Network Proxy

In local development, Vite serves the React bundle on port `5173` and forwards all `/api/*` requests to the backend server at `http://localhost:8080` with `changeOrigin: true` (configured in [vite.config.ts](../vite.config.ts)).

```mermaid
flowchart LR
    Browser["Browser (React App :5173)"] -->|"GET / HTTP assets"| Vite["Vite Dev Server (:5173)"]
    Browser -->|"POST /api/chat/stream (SSE)\nGET /api/chat/conversations/:id/messages\nDELETE /api/chat/conversations/:id"| Vite
    Vite -->|"Proxy /api -> http://localhost:8080"| Backend["Spring WebFlux Backend (:8080)"]
    Browser <-->|"Read/Write conversation metadata\n(agent_platform_conversations_v1)"| LocalStorage["Browser localStorage"]
```

### 3.2 UI Component Hierarchy & Data Flow

`App` ([src/App.tsx](../src/App.tsx)) acts as the single container/orchestrator component holding all application state and passing state slices + callbacks down to presentational child components.

```mermaid
flowchart TD
    Main["src/main.tsx\n(StrictMode + createRoot)"] --> App["App (src/App.tsx)\nState & Stream Orchestrator"]
    App -->|"conversations, activeId\nonSelect, onNewChat, onDelete"| Sidebar["Sidebar (src/components/Sidebar.tsx)"]
    App -->|"stepStatus"| StatusPill["StatusPill (src/components/StatusPill.tsx)"]
    App -->|"message (per ChatMessage)"| MessageBubble["MessageBubble (src/components/MessageBubble.tsx)"]
    App <-->|"streamChat, fetchConversationMessages,\ndeleteConversation"| ChatClient["chatClient (src/api/chatClient.ts)"]
```

#### Component Responsibilities

1. **`main.tsx`** ([src/main.tsx](../src/main.tsx))
   - Mounts `<App />` into `#root` wrapped in `<StrictMode>`.
   - Imports [src/index.css](../src/index.css) to load Tailwind styles.

2. **`App.tsx`** ([src/App.tsx](../src/App.tsx))
   - Owns all conversation metadata, active conversation selection, message list, input draft, loading/streaming flags, step status pill state, and `AbortController` reference.
   - Synchronizes `conversations` to `localStorage`.
   - Fetches persisted message history whenever `activeId` changes.
   - Manages the streaming lifecycle (`handleSend`, `handleStop`) and translates incoming `AgentEvent` frames into React state updates.
   - Renders the two-pane layout (`Sidebar` on the left; header with `StatusPill`, scrollable message viewport with `MessageBubble` list, and textarea footer on the right).

3. **`Sidebar.tsx`** ([src/components/Sidebar.tsx](../src/components/Sidebar.tsx))
   - Displays platform branding (`Agent Platform`, `Phase 1 · SSE + ChatMemory`, `v0.1` badge).
   - Provides the **New Chat** button (`onNewChat`).
   - Renders the list of `ConversationMeta` entries, highlighting `activeId` and revealing a hover-only delete button (`Trash2`) that stops event propagation (`e.stopPropagation()`) so deleting does not also select the conversation.

4. **`StatusPill.tsx`** ([src/components/StatusPill.tsx](../src/components/StatusPill.tsx))
   - Renders `null` when `stepStatus` is `null`.
   - Displays a color-coded badge with an icon (`Loader2` spinning for `RUNNING`, `CheckCircle2` for `DONE`, `XCircle` for `FAILED`) and `stepStatus.label`.

5. **`MessageBubble.tsx`** ([src/components/MessageBubble.tsx](../src/components/MessageBubble.tsx))
   - Aligns user messages right (`bg-indigo-600`, `User` icon) and non-user messages left (`Bot` icon).
   - Applies error styling (`border-rose-500/40 bg-rose-950/40 text-rose-200`) when `message.error` is truthy.
   - Renders an animated blinking caret (`animate-pulse`) inline while `message.isStreaming` is `true`.

---

## 4. Data Model & API Contracts

All domain types are defined in [src/types/chat.ts](../src/types/chat.ts) and [src/api/chatClient.ts](../src/api/chatClient.ts).

### 4.1 TypeScript Types

| Type | Fields | Purpose |
| :--- | :--- | :--- |
| `AgentEventType` | `'PLAN_CREATED' \| 'STEP_STATUS' \| 'TOKEN' \| 'APPROVAL_REQUIRED' \| 'DONE' \| 'ERROR'` | Enumerates server-emitted SSE event types. |
| `AgentEvent` | `type: AgentEventType`, `conversationId: string`, `content: string`, `metadata: Record<string, unknown>`, `timestamp: string` | JSON payload parsed from each SSE `data:` block. |
| `ChatMessage` | `id: string`, `role: 'user' \| 'assistant' \| 'system' \| 'tool'`, `content: string`, `isStreaming?: boolean`, `error?: boolean` | In-memory UI representation of a chat message. |
| `ConversationMeta` | `id: string`, `title: string`, `updatedAt: string` | Sidebar metadata stored in `localStorage`. |
| `StepStatusState` | `label: string`, `status: 'RUNNING' \| 'DONE' \| 'FAILED'` | Drives `StatusPill` appearance and text. |
| `StoredMessageDto` | `role: string`, `content: string` | DTO returned by the backend history endpoint (internal to `chatClient.ts`). |
| `StreamChatOptions` | `conversationId: string`, `message: string`, `signal?: AbortSignal`, `onEvent: (event: AgentEvent) => void` | Input contract for `streamChat()`. |

### 4.2 Backend API Endpoints

1. **Stream Chat Completion**
   - **Endpoint:** `POST /api/chat/stream`
   - **Headers:** `Content-Type: application/json`, `Accept: text/event-stream`
   - **Request Body:** `{ "conversationId": "<uuid>", "message": "<user prompt>" }`
   - **Response:** `text/event-stream` SSE stream of JSON-serialized `AgentEvent` frames.

2. **Load Conversation History**
   - **Endpoint:** `GET /api/chat/conversations/{conversationId}/messages`
   - **Response:** JSON array of `StoredMessageDto` (`{ role, content }[]`).

3. **Delete Conversation**
   - **Endpoint:** `DELETE /api/chat/conversations/{conversationId}`
   - **Response:** HTTP 2xx on success (errors are swallowed in `App.tsx` via `.catch(() => undefined)` so local deletion still completes).

---

## 5. State Management & Persistence Strategy

`App.tsx` maintains two distinct persistence boundaries:

| State | Storage Mechanism | Scope & Lifecycle |
| :--- | :--- | :--- |
| `conversations` (`ConversationMeta[]`) | React state + `localStorage` (`agent_platform_conversations_v1`) | Loaded synchronously on mount via `loadSavedConversations()`. Persisted via `useEffect` whenever `conversations` changes. |
| `activeId` (`string`) | React state | Initialized to `conversations[0].id`. Triggers history reload when changed. |
| `messages` (`ChatMessage[]`) | React state (hydrated from backend) | Fetched via `GET /api/chat/conversations/{id}/messages` on `activeId` change; appended optimistically on send and mutated incrementally on `TOKEN`/`ERROR`/`DONE`. |
| `input` (`string`) | React state | Controlled `<textarea>` draft; cleared immediately upon send. |
| `isStreaming` (`boolean`) | React state | Guards against concurrent sends and toggles the **Send** / **Stop** button. |
| `isLoadingHistory` (`boolean`) | React state | Controls the `"Loading conversation memory..."` placeholder when switching to an empty message list. |
| `stepStatus` (`StepStatusState \| null`) | React state | Reset to `null` on conversation switch/new chat; updated during streaming and errors/aborts. |
| `abortControllerRef` | `useRef<AbortController \| null>` | Holds the active request's `AbortController` so `handleStop`, `handleNewChat`, `handleSelectConversation`, and `handleDeleteConversation` can abort in-flight streams without triggering re-renders. |
| `bottomRef` | `useRef<HTMLDivElement \| null>` | Anchor element scrolled into view (`behavior: 'smooth'`) whenever `messages` changes. |

---

## 6. Detailed Execution Flows & Steps

### 6.1 Application Bootstrap & Initial Load

1. Browser loads `index.html` and executes `src/main.tsx`.
2. `App` initializes `conversations` synchronously via `loadSavedConversations()`:
   - Reads `localStorage.getItem('agent_platform_conversations_v1')`.
   - If a non-empty JSON array exists, returns it; otherwise (missing, empty, or parse error) creates a single default conversation using `createConversationMeta()` (`crypto.randomUUID()`, title `'New conversation'`, ISO `updatedAt`).
3. `activeId` initializes to `conversations[0].id`.
4. Two `useEffect` hooks run on initial render:
   - The persistence effect writes `conversations` back to `localStorage`.
   - The history-loading effect runs for `activeId` (see Section 6.2).

---

### 6.2 Conversation Switching & History Loading Flow

Triggered whenever `activeId` changes (initial mount, selecting another conversation in `Sidebar`, creating a new chat, or deleting the active conversation):

1. If the user clicked a different conversation while `isStreaming` is `true`, `handleSelectConversation(id)` calls `abortControllerRef.current?.abort()` before updating `activeId`.
2. The `useEffect([activeId])` hook sets a local `cancelled = false` flag, sets `isLoadingHistory = true`, and resets `stepStatus = null`.
3. `fetchConversationMessages(activeId)` issues `GET /api/chat/conversations/{activeId}/messages`.
4. **On success** (if `!cancelled`):
   - Filters returned `StoredMessageDto[]` to `m.role === 'user' || m.role === 'assistant'`.
   - Maps each entry to a `ChatMessage` with deterministic ID `` `${activeId}-${idx}` ``.
   - Updates `messages`.
5. **On failure** (if `!cancelled`, e.g., new conversation with no backend state yet or network error):
   - Clears `messages` to `[]`.
6. **In `finally`** (if `!cancelled`):
   - Sets `isLoadingHistory = false`.
7. **Cleanup function:** If `activeId` changes again before the fetch resolves, React invokes the cleanup function setting `cancelled = true`, preventing stale responses from overwriting the newly selected conversation's messages.

---

### 6.3 Message Submission & POST SSE Streaming Flow

Why a custom SSE parser? As documented in [src/api/chatClient.ts](../src/api/chatClient.ts), the browser's native `EventSource` API only supports `GET` requests. Because `/api/chat/stream` requires a `POST` JSON body (`{ conversationId, message }`), `streamChat()` uses `fetch()` paired with `response.body.getReader()` and manual SSE frame parsing.

```mermaid
sequenceDiagram
    actor User
    participant App as App.tsx
    participant Client as chatClient.streamChat
    participant API as Backend (/api/chat/stream)

    User->>App: Enter / Click Send
    App->>App: Trim input, create userMsg & placeholder assistantMsg (isStreaming: true)
    App->>App: Set isStreaming=true, stepStatus="Connecting..." (RUNNING)
    App->>App: Update conversation title (if "New conversation") & updatedAt
    App->>Client: streamChat({ conversationId, message, signal, onEvent })
    Client->>API: POST /api/chat/stream (Accept: text/event-stream)
    API-->>Client: HTTP 200 + ReadableStream chunks

    loop Read chunks until done
        Client->>Client: TextDecoder decode + normalize \r\n -> \n
        Client->>Client: Split buffer on "\n\n" boundaries
        Client->>Client: Extract "data:" lines, JSON.parse -> AgentEvent
        Client->>App: onEvent(event)
        alt event.type == STEP_STATUS
            App->>App: setStepStatus({ label, status })
        else event.type == TOKEN
            App->>App: Append event.content to assistantMsg
        else event.type == ERROR
            App->>App: Set error: true, isStreaming: false, fallback content
        else event.type == DONE
            App->>App: Set assistantMsg.isStreaming = false
        end
    end

    Client-->>App: Promise resolves (or rejects on error/abort)
    App->>App: finally: setIsStreaming(false), clear abortControllerRef, ensure isStreaming=false
```

#### Step-by-Step Breakdown of `handleSend()` & `streamChat()`

1. **Input Guard (`App.tsx`)**
   - `handleSend` is invoked via the Send button or `Enter` without `Shift` in the `<textarea>`.
   - Trims `input`; exits early if empty or if `isStreaming` is already `true`.

2. **Optimistic UI & Metadata Update (`App.tsx`)**
   - Creates `userMsg` (`role: 'user'`) and a placeholder `assistantMsg` (`role: 'assistant'`, `content: ''`, `isStreaming: true`) with `crypto.randomUUID()` IDs.
   - Clears `input`, appends both messages to `messages`, sets `isStreaming = true`, and sets `stepStatus = { label: 'Connecting...', status: 'RUNNING' }`.
   - Updates the active conversation in `conversations`: if its title is still `'New conversation'`, sets it to `trimmed.slice(0, 40)`, and refreshes `updatedAt`.

3. **Request & Reader Setup (`chatClient.ts`)**
   - `App.tsx` instantiates a `new AbortController()`, stores it in `abortControllerRef.current`, and calls `streamChat(...)`.
   - `streamChat` sends `POST /api/chat/stream`. If `!response.ok || !response.body`, it reads any error body text and throws an `Error`.
   - Acquires a `ReadableStreamDefaultReader` via `response.body.getReader()` and initializes a UTF-8 `TextDecoder` and string `buffer`.

4. **Incremental SSE Frame Parsing (`chatClient.ts`)**
   - In a `while (true)` loop, awaits `reader.read()`.
   - When a chunk arrives, decodes it with `{ stream: true }` and normalizes `\r\n` to `\n`, appending to `buffer`.
   - Searches for SSE event delimiters (`\n\n`). For every complete block:
     - Splits by `\n` and collects lines starting with `data:`, stripping `data:` and leading whitespace (`line.slice(5).trimStart()`).
     - Joins multiple `data:` lines with `\n`.
     - Parses JSON into `AgentEvent` and invokes `onEvent(event)`. Non-JSON frames (such as keepalives or comments) are silently ignored in `try/catch`.
   - After `done` becomes `true`, flushes remaining bytes with `decoder.decode()` and processes any trailing non-empty `buffer`.
   - Always releases the stream reader lock in `finally` (`reader.releaseLock()`).

5. **Event Handling (`App.tsx` `onEvent`)**
   - `STEP_STATUS`: Reads `(event.metadata?.status as StepStatusState['status']) ?? 'RUNNING'` and updates `stepStatus`.
   - `TOKEN`: Appends `event.content` to the matching `assistantId` message.
   - `ERROR`: Sets `error: true` and `isStreaming: false` on `assistantMsg`, preserving any tokens already received or falling back to `event.content || 'Failed to generate response.'`.
   - `DONE`: Marks `assistantMsg.isStreaming = false`.

6. **Error, Abort, and Cleanup Handling (`App.tsx`)**
   - If `streamChat` rejects:
     - Checks if `err instanceof DOMException && err.name === 'AbortError'`.
     - Updates `stepStatus` to `{ label: 'Generation stopped', status: 'FAILED' }` (on abort) or `{ label: 'Stream error', status: 'FAILED' }` (on network/HTTP failure).
     - Updates `assistantMsg`: on abort, sets content to `m.content || '[Cancelled]'` with `error: false`; on failure, sets content to `m.content || err.message` with `error: true`.
   - In `finally`: sets `isStreaming = false`, clears `abortControllerRef.current = null`, and guarantees `assistantMsg.isStreaming` is `false`.

---

### 6.4 Stream Cancellation Paths

An active stream can be aborted from four user actions:
1. **Clicking the Stop button** (`handleStop`) while `isStreaming` is `true`.
2. **Creating a new chat** (`handleNewChat`) while streaming.
3. **Switching to another conversation** (`handleSelectConversation`) while streaming.
4. **Deleting the active conversation** (`handleDeleteConversation`) while streaming.

All four invoke `abortControllerRef.current?.abort()`, which cancels the underlying `fetch` / `ReadableStream` via the `AbortSignal` passed to `streamChat`.

---

### 6.5 Conversation Creation & Deletion Flow

#### New Conversation (`handleNewChat`)
1. Aborts any active stream.
2. Creates a new `ConversationMeta` (`New conversation`) and prepends it to `conversations`.
3. Sets `activeId` to the new ID, clears `messages`, and resets `stepStatus` to `null`.
4. Note: Because `useEffect([activeId])` runs when `activeId` changes, it will also call `fetchConversationMessages(created.id)`, which falls back to `[]` if the backend has no stored messages for the new UUID.

#### Delete Conversation (`handleDeleteConversation`)
1. If `isStreaming && id === activeId`, aborts the active stream.
2. Calls `deleteConversation(id)` (`DELETE /api/chat/conversations/{id}`), ignoring network errors via `.catch(() => undefined)` so local cleanup still proceeds.
3. Filters `id` out of `conversations`:
   - **If no conversations remain:** creates a fresh `ConversationMeta`, sets `activeId` to it, clears `messages`, and stores `[fresh]`.
   - **If the deleted conversation was active and others remain:** switches `activeId` to `remaining[0].id` (which triggers history loading for that conversation).

---

## 7. Current Scope & Extensibility Notes

Based on the current implementation in [src/types/chat.ts](../src/types/chat.ts) and [src/App.tsx](../src/App.tsx):

- **Reserved / Forward-Declared Types:** `AgentEventType` defines `'PLAN_CREATED'` and `'APPROVAL_REQUIRED'`, and `ChatMessage['role']` includes `'system' | 'tool'`. In the current Phase 1 UI, `App.tsx` handles `'STEP_STATUS'`, `'TOKEN'`, `'ERROR'`, and `'DONE'`, and filters loaded history to `'user' | 'assistant'`. Future phases can handle `PLAN_CREATED` and `APPROVAL_REQUIRED` directly inside the `onEvent` callback in `App.tsx` and extend `MessageBubble.tsx` for `'system' | 'tool'` rendering.
- **Conversation List Authority:** Conversation titles and ordering are persisted client-side in `localStorage` (`agent_platform_conversations_v1`), whereas message contents are persisted server-side and fetched per `conversationId`.
- **Auto-Scroll Behavior:** Every token arrival updates `messages`, triggering `bottomRef.current?.scrollIntoView({ behavior: 'smooth' })`.
