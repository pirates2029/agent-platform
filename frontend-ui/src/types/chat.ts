export type AgentEventType =
  | 'PLAN_CREATED'
  | 'STEP_STATUS'
  | 'TOKEN'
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
  status: 'RUNNING' | 'DONE' | 'FAILED';
}
