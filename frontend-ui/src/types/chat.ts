export type AgentEventType =
  | 'PLAN_CREATED'
  | 'STEP_STATUS'
  | 'TOKEN'
  | 'TOOL_CALL'
  | 'TOOL_RESULT'
  | 'APPROVAL_REQUIRED'
  | 'DONE'
  | 'ERROR';

export interface AgentEvent {
  type: AgentEventType;
  conversationId: string;
  content: string;
  metadata: Record<string, unknown>;
  timestamp: string;
}

export interface ChatMessage {
  id: string;
  role: 'user' | 'assistant' | 'system' | 'tool';
  content: string;
  isStreaming?: boolean;
  error?: boolean;
}

export interface ConversationMeta {
  id: string;
  title: string;
  updatedAt: string;
}

export interface StepStatusState {
  label: string;
  status: 'RUNNING' | 'DONE' | 'FAILED' | 'READY' | 'UNAVAILABLE';
}

/** One MCP tool invocation (e.g. a Gmail search) observed during a chat turn. */
export interface ToolActivity {
  id: string;
  /** Tool name as reported by the backend, e.g. {@code gmail_search_threads}. */
  name: string;
  status: 'RUNNING' | 'SUCCESS' | 'FAILED';
  /** Arguments on TOOL_CALL, (truncated) result or error on TOOL_RESULT. */
  detail?: string;
}

/** Response of {@code GET /api/oauth/gmail/status} (never contains tokens). */
export interface GmailStatus {
  connected: boolean;
  hasRefreshToken: boolean;
  expiresAt: string | null;
  source: 'DATABASE' | 'ENV_REFRESH_TOKEN' | 'ENV_ACCESS_TOKEN' | 'NONE';
  /** Effective redirect URI that must be registered on the OAuth client. */
  redirectUri?: string;
  oauthConfigured?: boolean;
  /** Granted OAuth scopes for DATABASE tokens (null for env-token sources). */
  scope?: string | null;
}
