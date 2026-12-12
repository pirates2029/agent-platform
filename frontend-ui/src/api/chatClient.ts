import type { AgentEvent, GmailStatus } from '../types/chat';

interface StoredMessageDto {
  role: string;
  content: string;
}

export interface StreamChatOptions {
  conversationId: string;
  message: string;
  signal?: AbortSignal;
  onEvent: (event: AgentEvent) => void;
}

/**
 * Consumes a Spring WebFlux SSE stream over HTTP POST using fetch + ReadableStream.
 * Browser EventSource only supports GET, so POST streaming requires manual SSE frame parsing.
 */
export async function streamChat({
  conversationId,
  message,
  signal,
  onEvent,
}: StreamChatOptions): Promise<void> {
  const response = await fetch('/api/chat/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
    },
    body: JSON.stringify({ conversationId, message }),
    signal,
  });

  if (!response.ok || !response.body) {
    const errorText = await response.text().catch(() => '');
    throw new Error(errorText || `Request failed with status ${response.status}`);
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';

  const processBlock = (rawBlock: string) => {
    const dataLines: string[] = [];
    for (const line of rawBlock.split('\n')) {
      if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }
    if (dataLines.length === 0) {
      return;
    }
    const payload = dataLines.join('\n');
    try {
      const event = JSON.parse(payload) as AgentEvent;
      onEvent(event);
    } catch {
      // Ignore non-JSON keepalive/comment frames
    }
  };

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) {
        break;
      }
      buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n');

      let boundary = buffer.indexOf('\n\n');
      while (boundary !== -1) {
        const block = buffer.slice(0, boundary);
        buffer = buffer.slice(boundary + 2);
        if (block.trim()) {
          processBlock(block);
        }
        boundary = buffer.indexOf('\n\n');
      }
    }

    buffer += decoder.decode().replace(/\r\n/g, '\n');
    if (buffer.trim()) {
      processBlock(buffer);
    }
  } finally {
    reader.releaseLock();
  }
}

export async function fetchConversationMessages(
  conversationId: string
): Promise<StoredMessageDto[]> {
  const response = await fetch(
    `/api/chat/conversations/${encodeURIComponent(conversationId)}/messages`
  );
  if (!response.ok) {
    throw new Error(`Failed to load conversation history (${response.status})`);
  }
  return response.json() as Promise<StoredMessageDto[]>;
}

export async function deleteConversation(conversationId: string): Promise<void> {
  const response = await fetch(
    `/api/chat/conversations/${encodeURIComponent(conversationId)}`,
    { method: 'DELETE' }
  );
  if (!response.ok) {
    throw new Error(`Failed to clear conversation (${response.status})`);
  }
}

/** Gmail MCP connection state for the header badge; never contains tokens. */
export async function fetchGmailStatus(): Promise<GmailStatus> {
  const response = await fetch('/api/oauth/gmail/status');
  if (!response.ok) {
    throw new Error(`Failed to load Gmail status (${response.status})`);
  }
  return response.json() as Promise<GmailStatus>;
}

export async function disconnectGmail(): Promise<void> {
  const response = await fetch('/api/oauth/gmail/disconnect', { method: 'DELETE' });
  if (!response.ok) {
    throw new Error(`Failed to disconnect Gmail (${response.status})`);
  }
}
