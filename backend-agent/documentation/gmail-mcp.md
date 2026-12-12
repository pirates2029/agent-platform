# Gmail MCP Integration Guide

`backend-agent` connects to Google's hosted Gmail MCP server
(`https://gmailmcp.googleapis.com/mcp/v1`, Streamable HTTP) so the chat assistant can
search/read email and (depending on granted scopes) create drafts, label, and send —
with every tool execution surfaced live in the chat stream as `TOOL_CALL` / `TOOL_RESULT`
SSE events.

## How it works

```text
React UI ──"Connect Gmail"──▶ GET /api/oauth/gmail/authorize ──302──▶ Google consent screen
                                      │                                      │
                                      │◀── GET /api/oauth/gmail/callback ────┘
                                      ▼
                              gmail_oauth_token (PostgreSQL/H2, optional AES-GCM at rest)
                                      │
Chat turn: ChatService ──▶ GmailTokenService (valid access token, refresh-on-expiry)
                                      │
                              GmailAuthFilter (Bearer header, refresh + retry once on 401)
                                      │
                              SyncMcpToolCallbackProvider ──Streamable HTTP──▶ gmailmcp.googleapis.com
                                      │
                              ToolEventEmittingCallback ──▶ TOOL_CALL/TOOL_RESULT SSE events
```

Key properties:

- **No startup dependency on Gmail.** The MCP handshake is deferred to the first chat
  turn (`initialized: false`, `openConnectionOnStartup(false)`). A missing/expired token
  or a Gmail outage degrades the turn to a plain answer plus a `STEP_STATUS(UNAVAILABLE)`
  warning; the server always boots.
- **Single-account model.** Phase 1 has no app user accounts, so one Gmail account is
  connected per deployment (tokens stored in the `gmail_oauth_token` table, singleton row).
- **Sensitive actions.** When Gmail asks the client to confirm an action via MCP form
  elicitation (e.g. sending), the request is currently **declined** and the tool call fails
  safely. Interactive approvals are Phase 4 (`APPROVAL_REQUIRED` events). The granted
  OAuth scopes still decide what the server allows — see *Least-privilege scopes* below.

## Prerequisites (Google Cloud)

1. Create/select a Google Cloud project and enable **`gmail.googleapis.com`** and
   **`gmailmcp.googleapis.com`**.
2. Configure the **OAuth consent screen** (External for personal Gmail; Internal for
   Workspace). Add the scopes you want to grant (see below).
3. Create an OAuth 2.0 **Web application** client and enable
   **“Use this client for an AI-powered agent”** on it.
4. Add an authorized redirect URI:
   `http://localhost:8080/api/oauth/gmail/callback`
   (or set `GMAIL_OAUTH_REDIRECT_URI` to your own and register that).

### Least-privilege scopes

The server only exposes tools the token's scopes allow. Defaults in `application.properties`
request `gmail.readonly`, `gmail.compose`, and `gmail.modify` because the blueprint's
Phase 3/4 flows use drafts, labels, and sending. To run the assistant read-only, remove
`gmail.modify` (and optionally `gmail.compose`) from `app.gmail.oauth.scopes` and from
the consent screen — the model then only sees search/read tools.

## Configuration

| Env var | Purpose |
| --- | --- |
| `GMAIL_MCP_ENABLED` | Master switch for Gmail MCP (default `true`) |
| `GMAIL_OAUTH_CLIENT_ID` / `GMAIL_OAUTH_CLIENT_SECRET` | OAuth client from Google Cloud |
| `GMAIL_OAUTH_REDIRECT_URI` | Callback registered on the OAuth client (default `http://localhost:8080/api/oauth/gmail/callback`) |
| `GMAIL_TOKEN_ENCRYPTION_KEY` | Base64 32-byte key (`openssl rand -base64 32`) encrypting tokens at rest; without it tokens are stored plain (DB encryption then applies) |
| `GMAIL_ACCESS_TOKEN` | Dev shortcut: static access token (~1 h), no browser flow |
| `GMAIL_REFRESH_TOKEN` | Dev shortcut: refresh token, exchanged and then persisted like stored tokens |
| `GMAIL_MCP_SERVER_URL` | Override the MCP endpoint (default `https://gmailmcp.googleapis.com/mcp/v1`) |
| `APP_LOG_LEVEL` | SLF4J level for `com.pirates.*` (default `INFO`); set `DEBUG` for verbose diagnostics — token values, codes, and message/tool contents are never logged |

## Connect your account

1. Start the backend (and frontend):
   ```bash
   cd backend-agent && ./mvnw spring-boot:run -Dspring-boot.run.profiles=local
   cd frontend-ui  && npm run dev
   ```
2. Open the UI and click **Connect Gmail** (or `GET http://localhost:8080/api/oauth/gmail/authorize`).
3. Complete Google's consent screen. The callback stores the tokens and redirects to the
   UI (`?gmail=connected`); the header badge switches to **Gmail connected**.
4. Verify: `GET /api/oauth/gmail/status` → `{"connected":true,"hasRefreshToken":true,"source":"DATABASE",…}`

Disconnect any time via the badge's trash button or
`DELETE /api/oauth/gmail/disconnect`.

## Using it in chat

Ask email questions normally; the model picks Gmail tools itself and the UI shows a pill
per invocation (`Searching Gmail`, `Reading email`, …) while tokens stream:

- “Search my emails from last week about invoices and summarize them.”
- “List my unread emails from Alex.”
- “Create a draft reply to the HR thread saying I accept — don't send it.”

Important details:

- A `STEP_STATUS` event at turn start reports `READY (N tools)` (with the tool list in
  metadata) or `UNAVAILABLE` with the reason. The available tool set is whatever Google
  serves for your scopes (30 tools at time of writing, including `search_threads`,
  `get_thread`, `create_draft`, `send_message`, label/trash/filter operations).
- The system prompt instructs the model to never claim an email action happened without a
  tool result, and to say so plainly when Gmail is unavailable.

## Troubleshooting

| Symptom | Meaning / fix |
| --- | --- |
| `Error 400: redirect_uri_mismatch` on the Google consent screen | The `redirect_uri` sent by the backend is not registered on your OAuth client. Register the exact URI character-for-character (scheme, host, port, path — no trailing slash): for local dev `http://localhost:8080/api/oauth/gmail/callback` under **APIs & Services → Credentials → your OAuth 2.0 Client ID (Web application) → Authorized redirect URIs**. The effective URI is printed in the server log on every authorize attempt (`Starting Gmail OAuth flow with redirect_uri=…`) and returned by `GET /api/oauth/gmail/status` as `redirectUri`. If you reach the backend via a different host/port (e.g. `127.0.0.1:8081` or a tunnel), either register that derived URI too or pin `GMAIL_OAUTH_REDIRECT_URI` to the registered value. |
| `Gmail is not connected…` step | No stored/env token. Click **Connect Gmail** or set `GMAIL_OAUTH_CLIENT_ID/SECRET` first. |
| `Gmail MCP unavailable: Can't parse the jsonResponse…`, `…rejected the access token (HTTP 401)…`, or `Gmail MCP returned HTTP 403…` | Google returned an HTTP error for `tools/list` (401 = token rejected/expired/revoked; 403 = `gmailmcp.googleapis.com` API not enabled in your project, consent missing gmail scopes, or Workspace Developer Preview enrollment required — the SDK wraps such bodies in a misleading "Can't parse" dump, so the server log now surfaces the real status + Google's error snippet). Fix: restart the backend with current env vars, verify APIs enabled + scopes, **Disconnect Gmail** and reconnect via **Connect Gmail**. A stale `GMAIL_ACCESS_TOKEN` env shortcut (≈1 h lifetime) causes the same 401s — remove it and use the OAuth flow. Check `GET /api/oauth/gmail/status` (`source`, `expiresAt`, `oauthConfigured`) and the server log (`Gmail MCP returned HTTP …`) to see which case you hit. Note: for consent screens left in *Testing* mode, Google expires refresh tokens after 7 days — publish the app or reconnect weekly. |
| `Google's Structured Output schema doesn't support $defs property` (in server log, turn fails after `READY`) | Gmail tools such as `create_draft`/`send_message` use JSON Schema `$defs`/`$ref`, which Gemini's converter rejects. Fixed by `ToolSchemaSanitizer` (inlines `$defs` at `$ref` sites in `ToolEventEmittingCallback`); if you see this, restart the backend on a current build. |
| Caps/no tools in READY step | Scopes granted on the consent screen limit the tool set; re-consent after changing scopes |
| Tokens not encrypted | Set `GMAIL_TOKEN_ENCRYPTION_KEY` before connecting; a warning is logged otherwise |
| Disable Gmail entirely | `GMAIL_MCP_ENABLED=false` (chat then runs exactly as Phase 1) |

For deep diagnostics set `--logging.level.com.pirates.service=DEBUG` (full MCP failure
stack traces are logged there; WARN/SSE messages are intentionally truncated summaries).
