import { useEffect, useRef, useState } from 'react';
import { CheckCircle2, Loader2, Mail, Send, Square, Trash2, XCircle } from 'lucide-react';
import {
  deleteConversation,
  disconnectGmail,
  fetchConversationMessages,
  fetchGmailStatus,
  streamChat,
} from './api/chatClient';
import { MessageBubble } from './components/MessageBubble';
import { Sidebar } from './components/Sidebar';
import { StatusPill } from './components/StatusPill';
import type {
  ChatMessage,
  ConversationMeta,
  GmailStatus,
  StepStatusState,
  ToolActivity,
} from './types/chat';

const STORAGE_KEY = 'agent_platform_conversations_v1';

const TOOL_LABELS: Record<string, string> = {
  search_threads: 'Searching Gmail',
  search_messages: 'Searching Gmail',
  get_thread: 'Reading email thread',
  get_message: 'Reading email',
  list_labels: 'Listing Gmail labels',
  create_label: 'Creating Gmail label',
  list_drafts: 'Listing drafts',
  get_draft: 'Reading draft',
  create_draft: 'Creating draft',
  update_draft: 'Updating draft',
  send_message: 'Sending email',
  reply: 'Replying to email',
  forward: 'Forwarding email',
};

function friendlyToolLabel(toolName: string): string {
  const bare = toolName.replace(/^gmail_/, '');
  const known = TOOL_LABELS[bare];
  if (known) return known;
  return bare
    .replace(/_/g, ' ')
    .replace(/\b\w/g, (c) => c.toUpperCase());
}

function createConversationMeta(): ConversationMeta {
  return {
    id: crypto.randomUUID(),
    title: 'New conversation',
    updatedAt: new Date().toISOString(),
  };
}

function loadSavedConversations(): ConversationMeta[] {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (raw) {
      const parsed = JSON.parse(raw) as ConversationMeta[];
      if (Array.isArray(parsed) && parsed.length > 0) {
        return parsed;
      }
    }
  } catch {
    // Fallback to a fresh conversation if storage is unavailable or corrupted
  }
  return [createConversationMeta()];
}

export default function App() {
  const [conversations, setConversations] = useState<ConversationMeta[]>(
    loadSavedConversations
  );
  const [activeId, setActiveId] = useState<string>(() => conversations[0].id);
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [input, setInput] = useState('');
  const [isStreaming, setIsStreaming] = useState(false);
  const [isLoadingHistory, setIsLoadingHistory] = useState(false);
  const [stepStatus, setStepStatus] = useState<StepStatusState | null>(null);
  const [toolActivity, setToolActivity] = useState<ToolActivity[]>([]);
  const [gmailStatus, setGmailStatus] = useState<GmailStatus | null>(null);

  const abortControllerRef = useRef<AbortController | null>(null);
  const bottomRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(conversations));
  }, [conversations]);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages, toolActivity]);

  // Gmail connection state for the header badge. The OAuth callback redirects
  // back with ?gmail=connected; refresh the badge and strip the query param.
  useEffect(() => {
    fetchGmailStatus()
      .then(setGmailStatus)
      .catch(() => setGmailStatus(null));
    const params = new URLSearchParams(window.location.search);
    if (params.get('gmail') === 'connected') {
      params.delete('gmail');
      const query = params.toString();
      window.history.replaceState(null, '', query ? `?${query}` : window.location.pathname);
    }
  }, []);

  const handleDisconnectGmail = async () => {
    await disconnectGmail().catch(() => undefined);
    fetchGmailStatus()
      .then(setGmailStatus)
      .catch(() => setGmailStatus(null));
  };

  useEffect(() => {
    let cancelled = false;
    setIsLoadingHistory(true);
    setStepStatus(null);
    setToolActivity([]);

    fetchConversationMessages(activeId)
      .then((stored) => {
        if (cancelled) return;
        setMessages(
          stored
            .filter((m) => m.role === 'user' || m.role === 'assistant')
            .map((m, idx) => ({
              id: `${activeId}-${idx}`,
              role: m.role as 'user' | 'assistant',
              content: m.content,
            }))
        );
      })
      .catch(() => {
        if (!cancelled) {
          setMessages([]);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setIsLoadingHistory(false);
        }
      });

    return () => {
      cancelled = true;
    };
  }, [activeId]);

  const handleNewChat = () => {
    if (isStreaming) {
      abortControllerRef.current?.abort();
    }
    const created = createConversationMeta();
    setConversations((prev) => [created, ...prev]);
    setActiveId(created.id);
    setMessages([]);
    setStepStatus(null);
    setToolActivity([]);
  };

  const handleSelectConversation = (id: string) => {
    if (id === activeId) return;
    if (isStreaming) {
      abortControllerRef.current?.abort();
    }
    setActiveId(id);
  };

  const handleDeleteConversation = async (id: string) => {
    if (isStreaming && id === activeId) {
      abortControllerRef.current?.abort();
    }
    await deleteConversation(id).catch(() => undefined);

    setConversations((prev) => {
      const remaining = prev.filter((c) => c.id !== id);
      if (remaining.length === 0) {
        const fresh = createConversationMeta();
        setActiveId(fresh.id);
        setMessages([]);
        return [fresh];
      }
      if (id === activeId) {
        setActiveId(remaining[0].id);
      }
      return remaining;
    });
  };

  const handleStop = () => {
    abortControllerRef.current?.abort();
  };

  const handleSend = async () => {
    const trimmed = input.trim();
    if (!trimmed || isStreaming) return;

    const userMsg: ChatMessage = {
      id: crypto.randomUUID(),
      role: 'user',
      content: trimmed,
    };
    const assistantId = crypto.randomUUID();
    const assistantMsg: ChatMessage = {
      id: assistantId,
      role: 'assistant',
      content: '',
      isStreaming: true,
    };

    setInput('');
    setMessages((prev) => [...prev, userMsg, assistantMsg]);
    setIsStreaming(true);
    setToolActivity([]);
    setStepStatus({ label: 'Connecting...', status: 'RUNNING' });

    setConversations((prev) =>
      prev.map((c) =>
        c.id === activeId
          ? {
              ...c,
              title:
                c.title === 'New conversation'
                  ? trimmed.slice(0, 40)
                  : c.title,
              updatedAt: new Date().toISOString(),
            }
          : c
      )
    );

    const controller = new AbortController();
    abortControllerRef.current = controller;

    try {
      await streamChat({
        conversationId: activeId,
        message: trimmed,
        signal: controller.signal,
        onEvent: (event) => {
          if (event.type === 'STEP_STATUS') {
            const status =
              (event.metadata?.status as StepStatusState['status']) ?? 'RUNNING';
            setStepStatus({ label: event.content, status });
          } else if (event.type === 'TOOL_CALL') {
            const toolName = (event.metadata?.toolName as string) ?? event.content;
            setToolActivity((prev) => [
              ...prev,
              { id: crypto.randomUUID(), name: toolName, status: 'RUNNING', detail: event.content },
            ]);
            setStepStatus({ label: friendlyToolLabel(toolName), status: 'RUNNING' });
          } else if (event.type === 'TOOL_RESULT') {
            const toolName = (event.metadata?.toolName as string) ?? event.content;
            const resultStatus =
              event.metadata?.status === 'FAILED' ? 'FAILED' : 'SUCCESS';
            setToolActivity((prev) => {
              let idx = -1;
              for (let i = prev.length - 1; i >= 0; i--) {
                if (prev[i].name === toolName && prev[i].status === 'RUNNING') {
                  idx = i;
                  break;
                }
              }
              if (idx === -1) {
                return [
                  ...prev,
                  { id: crypto.randomUUID(), name: toolName, status: resultStatus, detail: event.content },
                ];
              }
              return prev.map((t, i) =>
                i === idx ? { ...t, status: resultStatus, detail: event.content } : t
              );
            });
          } else if (event.type === 'TOKEN') {
            setMessages((prev) =>
              prev.map((m) =>
                m.id === assistantId
                  ? { ...m, content: m.content + event.content }
                  : m
              )
            );
          } else if (event.type === 'ERROR') {
            setMessages((prev) =>
              prev.map((m) =>
                m.id === assistantId
                  ? {
                      ...m,
                      content:
                        m.content || event.content || 'Failed to generate response.',
                      isStreaming: false,
                      error: true,
                    }
                  : m
              )
            );
          } else if (event.type === 'DONE') {
            setMessages((prev) =>
              prev.map((m) =>
                m.id === assistantId ? { ...m, isStreaming: false } : m
              )
            );
          }
        },
      });
    } catch (err) {
      const aborted = err instanceof DOMException && err.name === 'AbortError';
      setStepStatus(
        aborted
          ? { label: 'Generation stopped', status: 'FAILED' }
          : { label: 'Stream error', status: 'FAILED' }
      );
      setMessages((prev) =>
        prev.map((m) =>
          m.id === assistantId
            ? {
                ...m,
                content: aborted
                  ? m.content || '[Cancelled]'
                  : m.content ||
                    (err instanceof Error ? err.message : 'Connection failed'),
                isStreaming: false,
                error: !aborted,
              }
            : m
        )
      );
    } finally {
      setIsStreaming(false);
      abortControllerRef.current = null;
      setMessages((prev) =>
        prev.map((m) =>
          m.id === assistantId ? { ...m, isStreaming: false } : m
        )
      );
    }
  };

  return (
    <div className="flex h-screen bg-[#FFFDF5] text-stone-900">
      <Sidebar
        conversations={conversations}
        activeId={activeId}
        onSelect={handleSelectConversation}
        onNewChat={handleNewChat}
        onDelete={handleDeleteConversation}
      />

      <main className="flex flex-1 flex-col min-w-0 bg-[#FFFDF5]">
        <header className="flex h-14 items-center justify-between border-b border-yellow-200 bg-yellow-50/80 px-6">
          <div className="flex items-center gap-3 min-w-0">
            <h2 className="truncate text-sm font-medium text-stone-800">
              Conversation{' '}
              <span className="font-mono text-xs text-amber-700/70">
                {activeId.slice(0, 8)}
              </span>
            </h2>
          </div>
          <div className="flex items-center gap-3">
            {gmailStatus?.connected ? (
              <span className="inline-flex items-center gap-1.5 rounded-full border border-lime-300 bg-lime-100 px-3 py-1 text-xs font-medium text-lime-800">
                <Mail className="h-3.5 w-3.5" />
                Gmail connected
                <button
                  type="button"
                  onClick={() => void handleDisconnectGmail()}
                  title="Disconnect Gmail"
                  className="ml-1 rounded-full p-0.5 text-lime-700 transition hover:bg-lime-200 hover:text-lime-900"
                >
                  <Trash2 className="h-3 w-3" />
                </button>
              </span>
            ) : (
              <a
                href="/api/oauth/gmail/authorize"
                className="inline-flex items-center gap-1.5 rounded-full border border-yellow-300 bg-white px-3 py-1 text-xs font-medium text-stone-700 shadow-sm transition hover:bg-yellow-100"
              >
                <Mail className="h-3.5 w-3.5 text-amber-600" />
                Connect Gmail
              </a>
            )}
            <StatusPill stepStatus={stepStatus} />
          </div>
        </header>

        <div className="flex-1 overflow-y-auto px-6 py-6">
          <div className="mx-auto max-w-3xl space-y-5">
            {isLoadingHistory && messages.length === 0 ? (
              <p className="text-center text-sm text-amber-800/70">
                Loading conversation memory...
              </p>
            ) : messages.length === 0 ? (
              <div className="rounded-2xl border border-dashed border-yellow-300 bg-yellow-50/90 p-8 text-center">
                <h3 className="text-base font-semibold text-stone-900">
                  Phase 1 Core Streaming Chat
                </h3>
                <p className="mt-2 text-sm text-stone-600">
                  Messages stream via Spring WebFlux SSE and persist in PostgreSQL
                  via Spring AI <code className="rounded bg-yellow-200/80 px-1.5 py-0.5 font-medium text-amber-900">ChatMemory</code>.
                  Use “Connect Gmail” above to let the assistant search and read your inbox.
                </p>
              </div>
            ) : (
              messages.map((msg) => <MessageBubble key={msg.id} message={msg} />)
            )}
            {toolActivity.length > 0 && (
              <div className="flex flex-wrap gap-2">
                {toolActivity.map((tool) => (
                  <span
                    key={tool.id}
                    title={tool.detail}
                    className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-medium ${
                      tool.status === 'FAILED'
                        ? 'border-rose-200 bg-rose-50 text-rose-700'
                        : 'border-yellow-300 bg-yellow-50 text-stone-700'
                    }`}
                  >
                    <Mail className="h-3.5 w-3.5 text-amber-600" />
                    {friendlyToolLabel(tool.name)}
                    {tool.status === 'RUNNING' && (
                      <Loader2 className="h-3 w-3 animate-spin text-amber-600" />
                    )}
                    {tool.status === 'SUCCESS' && (
                      <CheckCircle2 className="h-3 w-3 text-lime-600" />
                    )}
                    {tool.status === 'FAILED' && <XCircle className="h-3 w-3" />}
                  </span>
                ))}
              </div>
            )}
            <div ref={bottomRef} />
          </div>
        </div>

        <footer className="border-t border-yellow-200 bg-yellow-50/80 p-4">
          <div className="mx-auto flex max-w-3xl items-end gap-3">
            <textarea
              rows={1}
              value={input}
              onChange={(e) => setInput(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.shiftKey) {
                  e.preventDefault();
                  void handleSend();
                }
              }}
              placeholder="Ask anything... (Enter to send, Shift+Enter for new line)"
              className="max-h-40 min-h-[44px] flex-1 resize-none rounded-xl border border-yellow-300 bg-white px-4 py-2.5 text-sm text-stone-900 placeholder-stone-400 shadow-sm focus:border-amber-400 focus:outline-none focus:ring-2 focus:ring-yellow-300/60"
            />
            {isStreaming ? (
              <button
                type="button"
                onClick={handleStop}
                className="flex h-11 items-center gap-2 rounded-xl bg-rose-500 px-4 text-sm font-medium text-white shadow-sm transition hover:bg-rose-600"
              >
                <Square className="h-4 w-4" />
                Stop
              </button>
            ) : (
              <button
                type="button"
                onClick={() => void handleSend()}
                disabled={!input.trim()}
                className="flex h-11 items-center gap-2 rounded-xl bg-yellow-400 px-4 text-sm font-semibold text-stone-950 shadow-sm transition hover:bg-yellow-300 disabled:cursor-not-allowed disabled:opacity-40"
              >
                <Send className="h-4 w-4" />
                Send
              </button>
            )}
          </div>
        </footer>
      </main>
    </div>
  );
}
