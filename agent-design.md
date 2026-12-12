# Spring Boot AI Agent Design Blueprint

**Target Stack:** Spring Boot 4.2 (Java 21/25), Spring AI 2.1, Model Context Protocol (MCP), Spring WebFlux (SSE), React + TypeScript UI (or Vaadin)

---

## 1. High-Level Architecture

The core design principle is to keep **control flow and safety in deterministic Java workflows**, while letting the LLM handle **planning, tool selection, and synthesis** across uniform **MCP (Model Context Protocol)** servers.

```text
+-------------------------------------------------------------------+
|                        Frontend Chat UI                           |
|   React (Vite + Tailwind) OR Vaadin  <-- SSE (/api/chat/stream)   |
|   - Streaming tokens, Live Plan/Step Progress, Approval Cards     |
+---------------------------------+---------------------------------+
                                  | HTTP POST + SSE (WebFlux)
+---------------------------------v---------------------------------+
|                 Spring Boot 4.2 Agent Backend                     |
|                                                                   |
|  +------------------+      +-----------------------------------+  |
|  |  Intent Router   | ---> |         Planner Component         |  |
|  +------------------+      | (Structured Output -> PlanSteps)  |  |
|                            +-----------------+-----------------+  |
|                                              |                    |
|  +-------------------------------------------v-----------------+  |
|  |                Defined Workflow Engine                      |  |
|  |  1. Morning Briefing (Parallel Fan-Out + Synthesis)         |  |
|  |  2. Email Triage & Draft (Evaluator-Optimizer + HITL)       |  |
|  |  3. Ad-hoc Plan Executor (Bounded DAG / Loop)               |  |
|  +--+------------------------+------------------------+--------+  |
|     |                        |                        |           |
|  +--v-----------+   +--------v-------+   +------------v--------+  |
|  | ChatMemory & |   | Dynamic MCP    |   | HITL Approval Gate  |  |
|  | Postgres DB  |   | Tool Registry  |   | (Pause/Resume State)|  |
|  +--------------+   +--------+-------+   +---------------------+  |
+------------------------------+------------------------------------+
                               | MCP (STDIO / Streamable HTTP / SSE)
         +---------------------+---------------------+
         v                     v                     v
+-----------------+   +-----------------+   +---------------------+
|  Gmail MCP      |   |  Yahoo Mail MCP |   |  News MCP Server    |
| (OAuth2 / API)  |   | (IMAP / Token)  |   | (RSS + Search API)  |
+-----------------+   +-----------------+   +---------------------+
```

---

## 2. Step-by-Step Design

### Step 1: Project Foundation & Stack
* **Runtime:** Java 21 or 25 (with virtual threads enabled via `spring.threads.virtual.enabled=true`).
* **Core Dependencies:**
  * `spring-boot-starter-webflux` — non-blocking SSE streaming for chat responses and live workflow status events.
  * `spring-ai-starter-model-openai` / `anthropic` / `google-genai` — LLM provider integration via `ChatClient`.
  * `spring-ai-starter-mcp-client` — connects to external MCP servers and binds discovered tools to `ChatClient`.
  * `spring-boot-starter-data-jpa` + PostgreSQL — conversation history, user mail-account metadata, pending HITL approvals, and audit logs.
  * `spring-boot-starter-security` + OAuth2 Client — user authentication and provider token management.

---

### Step 2: Designing a Good UI
An agent UI needs more than a plain message list—users need transparency into multi-step planning and control over side effects like sending email.

* **Recommended Frontend Options:**
  * **Option A (Best UX & Flexibility):** **React + TypeScript + Vite + Tailwind/shadcn** consuming **Server-Sent Events (`Flux<ServerSentEvent<AgentEvent>>`)** from Spring WebFlux.
  * **Option B (100% Pure Java):** **Vaadin** using `UI.access()` server push to avoid maintaining a separate Node.js/TypeScript build.
* **Key UI Capabilities:**
  1. **Typed SSE Stream Events:** Emit structured events rather than raw strings:
     * `PLAN_CREATED` — renders a collapsible step-by-step checklist.
     * `STEP_STATUS` — updates live step state (`RUNNING`, `DONE`, `FAILED`, e.g., *"Searching Gmail..."*, *"Fetching Tech News..."*).
     * `TOKEN` — streams the final markdown response token-by-token.
     * `APPROVAL_REQUIRED` — renders an interactive card with **Approve / Edit / Reject** actions before sending or deleting an email.
  2. **Source Badges & Citations:** Label email snippets with `[Gmail]` or `[Yahoo]` and news items with source name, publish timestamp, and clickable URL.
  3. **Connector Status Drawer:** Displays live MCP connection health (`Gmail: Connected`, `Yahoo: Connected`, `News: Online`) and lets users toggle active providers per conversation.

---

### Step 3: Connecting Gmail & Yahoo via MCP Servers
Instead of hardcoding Gmail SDK and JavaMail/IMAP logic inside the chatbot backend, treat each mail provider as an **MCP Server** exposing a consistent tool contract (`search_emails`, `read_email`, `list_labels`, `create_draft`, `send_email`).

* **Provider Setup:**
  * **Gmail MCP Server:** Uses Google OAuth2 (`XOAUTH2` / Gmail API). Runs as a local `stdio` subprocess or remote `streamable-http` service.
  * **Yahoo Mail MCP Server:** Connects to `imap.mail.yahoo.com:993` (SSL) using OAuth2 or a Yahoo App Password (via an IMAP MCP server or a custom Spring AI `@McpTool` server built with Jakarta Mail).
* **Spring AI MCP Client Configuration (`application.properties`):**
  ```yaml
  spring:
    ai:
      mcp:
        client:
          enabled: true
          type: SYNC
          request-timeout: 30s
          streamable-http:
            connections:
              gmail:
                url: "http://localhost:9001"
              yahoo:
                url: "http://localhost:9002"
              news:
                url: "http://localhost:9003"
  ```
* **Dynamic Per-Request Scoping & Namespacing:**
  * Spring AI namespaces discovered tools by client name (e.g., `gmail_search_emails`, `yahoo_search_emails`), avoiding collisions across providers.
  * Wrap `SyncMcpToolCallbackProvider` in a `DynamicMcpToolService` to filter `List<McpSyncClient>` per user/request (e.g., only attach `gmail` tools if the user has not linked Yahoo).
* **Security Guardrail:**
  * Never let the LLM invoke `send_email` or `delete_email` unattended. Expose `create_draft` to the LLM while gating `send_draft` behind a **Human-in-the-Loop (HITL)** approval card in the UI.

---

### Step 4: Adding the Latest News Capability
Keep news aligned with the MCP architecture so the Planner treats news tools identically to mail tools.

* **Custom `news-mcp-server` (Spring Boot + `spring-ai-starter-mcp-server-webmvc`):**
  Expose focused `@McpTool` methods:
  * `getTopHeadlines(category, country, limit)` — aggregates RSS/Atom feeds (e.g., Rome Tools) and/or a News API (NewsAPI, GNews, Guardian, Hacker News).
  * `searchLatestNews(query, sinceHours)` — queries fresh articles within a strict time window (e.g., last 24h) or wraps a web-search MCP (such as Tavily/Brave MCP).
  * `readArticleSummary(url)` — fetches and strips HTML boilerplate (e.g., via Jsoup) before returning text.
* **Benefits of a Dedicated News MCP Server:**
  * Enables Caffeine/Redis feed caching (5–15 min TTL) to avoid upstream rate limits.
  * Enforces compact output schemas (`title`, `source`, `publishedAt`, `url`, `summary`) so raw HTML does not bloat LLM context windows.

---

### Step 5: Planner Component & Defined Workflows
Combining a structured **Planner** with **predefined Java workflow templates** keeps agent execution predictable, bounded, and easy to debug.

1. **Intent Router (`IntentClassifier`):**
   * Uses a fast model with `.entity(RoutingDecision.class)` to classify incoming prompts:
     * `DIRECT_CHAT` — no external tools required.
     * `PREDEFINED_WORKFLOW` — matches a known workflow (`MORNING_BRIEFING`, `EMAIL_TRIAGE_REPLY`, `NEWS_CROSS_REFERENCE`).
     * `DYNAMIC_PLAN` — novel multi-step request handled by the general plan executor.

2. **Planner Component (`ExecutionPlanner`):**
   * Uses Spring AI structured output (`.entity(ExecutionPlan.class)`) to decompose requests into typed steps before executing tools:
     ```java
     public record ExecutionPlan(
         String goal,
         List<PlanStep> steps
     ) {}

     public record PlanStep(
         int stepNumber,
         StepDomain domain,        // GMAIL, YAHOO, NEWS, SYNTHESIS
         String instruction,       // What to fetch or compute
         List<Integer> dependsOn,  // Enables parallel execution of independent steps
         boolean requiresApproval  // True for send/delete actions
     ) {}
     ```
   * Immediately emit `ExecutionPlan` over SSE so the UI displays the execution plan in real time.

3. **Defined Workflows (Deterministic Java Control Flow):**
   * **Workflow 1: Morning Briefing (`Orchestrator-Workers` / Parallel Fan-Out)**
     * *Step 1 (Parallel via `CompletableFuture` on Virtual Threads):*
       * Worker A queries `gmail` MCP for unread/priority emails (last 24h).
       * Worker B queries `yahoo` MCP for unread emails (last 24h).
       * Worker C queries `news` MCP for top headlines matching saved user interests.
     * *Step 2 (Synthesizer):* Merges outputs into a structured digest (Action Items, Urgent Emails, Top News, Overlapping Topics) and streams to the UI.
   * **Workflow 2: Email Triage & Reply (`Evaluator-Optimizer` + HITL)**
     * *Step 1:* Fetch target email thread from Gmail or Yahoo MCP.
     * *Step 2 (Generator):* Draft reply using user tone preferences.
     * *Step 3 (Evaluator loop, capped at `MAX_ITERATIONS = 2`):* Evaluator `ChatClient` checks factual accuracy against the source email, tone, and completeness using `.entity(EvaluationResult.class)`.
     * *Step 4 (HITL Pause):* Persist draft as `PENDING_APPROVAL`, emit `APPROVAL_REQUIRED` over SSE, and execute `send_email` only after user confirmation via `POST /api/approvals/{id}/confirm`.
   * **Workflow 3: News-to-Inbox Cross-Reference**
     * *Step 1:* Fetch latest news on a topic (e.g., *"AI regulation"* or *"rate cuts"*).
     * *Step 2:* Extract key entities/keywords and search both `gmail` and `yahoo` MCP servers for matching newsletters, alerts, or threads.
     * *Step 3:* Produce a side-by-side summary linking public news to private inbox context.

4. **Safety & Resilience Bounds:**
   * Cap planner steps (e.g., max 6 steps) and tool-call iterations.
   * Enforce per-MCP timeouts and graceful degradation (if Yahoo MCP times out, still return Gmail + News with a partial-failure warning badge).

---

### Step 6: Memory, Persistence & Observability
* **Short-Term Conversation Memory:** Spring AI `ChatMemory` backed by `JdbcChatMemoryRepository` (PostgreSQL) keyed by `conversationId`.
* **Long-Term User Profile:** Store user preferences in Postgres (preferred news categories, linked mail providers, signature/tone rules) and inject them into the Planner system prompt.
* **Observability:** Enable Spring Boot Actuator + Micrometer tracing to capture latency, token usage, and error rates per `ChatClient` call, planner step, and MCP tool invocation.

---

## 3. Suggested Workspace Layout & Build Phases

```text
agent-platform/
├── backend-agent/              # Spring Boot 4.2 + Spring AI 2.1 + WebFlux SSE
│   ├── api/                    # ChatController (SSE), ApprovalController
│   ├── planner/                # IntentRouter, ExecutionPlanner, PlanRecords
│   ├── workflow/               # MorningBriefingWorkflow, EmailTriageWorkflow, PlanExecutor
│   ├── mcp/                    # DynamicMcpToolService, HitlToolInterceptor
│   └── memory/                 # ChatMemory config, UserPreference entity
├── mcp-servers/
│   ├── news-mcp-server/        # Custom Spring AI @McpTool server (RSS + News API)
│   ├── yahoo-imap-mcp-server/  # Custom/containerized IMAP MCP server for Yahoo
│   └── gmail-mcp-server/       # OAuth2 Gmail MCP server
└── frontend-ui/                # React + TypeScript + Vite + Tailwind (SSE client)
```

### Recommended Implementation Order
1. **Phase 1 (Core Chat + Streaming UI):** Spring Boot 4.2 + WebFlux SSE endpoint + React chat UI backed by `ChatMemory`.
2. **Phase 2 (News MCP + Planner):** Build `news-mcp-server` with `@McpTool`, connect via `spring-ai-starter-mcp-client`, and wire `ExecutionPlanner` with SSE step progress.
3. **Phase 3 (Gmail & Yahoo MCPs):** Connect Gmail and Yahoo MCP servers (read/search first), implement `DynamicMcpToolService`, and build the **Morning Briefing** parallel workflow.
4. **Phase 4 (Write Actions & HITL):** Add the **Email Triage (Evaluator-Optimizer)** workflow with UI approval cards, OAuth/token hardening, and Actuator metrics.
