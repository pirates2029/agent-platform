import { useEffect, useRef, useState } from 'react';
import { Send, Square } from 'lucide-react';
import {
  deleteConversation,
  fetchConversationMessages,
  streamChat,
} from './api/chatClient';
import { MessageBubble } from './components/MessageBubble';
import { Sidebar } from './components/Sidebar';
import { StatusPill } from './components/StatusPill';
import type {
  ChatMessage,
  ConversationMeta,
  StepStatusState,
} from './types/chat';

const STORAGE_KEY = 'agent_platform_conversations_v1';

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

  const abortControllerRef = useRef<AbortController | null>(null);
  const bottomRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(conversations));
  }, [conversations]);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages]);

  useEffect(() => {
    let cancelled = false;
    setIsLoadingHistory(true);
    setStepStatus(null);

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
    <div className="flex h-screen bg-slate-950 text-slate-100">
      <Sidebar
        conversations={conversations}
        activeId={activeId}
        onSelect={handleSelectConversation}
        onNewChat={handleNewChat}
        onDelete={handleDeleteConversation}
      />

      <main className="flex flex-1 flex-col min-w-0">
        <header className="flex h-14 items-center justify-between border-b border-slate-800 px-6">
          <div className="flex items-center gap-3 min-w-0">
            <h2 className="truncate text-sm font-medium text-slate-200">
              Conversation{' '}
              <span className="font-mono text-xs text-slate-500">
                {activeId.slice(0, 8)}
              </span>
            </h2>
          </div>
          <StatusPill stepStatus={stepStatus} />
        </header>

        <div className="flex-1 overflow-y-auto px-6 py-6">
          <div className="mx-auto max-w-3xl space-y-5">
            {isLoadingHistory && messages.length === 0 ? (
              <p className="text-center text-sm text-slate-500">
                Loading conversation memory...
              </p>
            ) : messages.length === 0 ? (
              <div className="rounded-2xl border border-dashed border-slate-800 p-8 text-center">
                <h3 className="text-base font-medium text-slate-200">
                  Phase 1 Core Streaming Chat
                </h3>
                <p className="mt-2 text-sm text-slate-400">
                  Messages stream via Spring WebFlux SSE and persist in PostgreSQL
                  via Spring AI <code className="text-indigo-300">ChatMemory</code>.
                </p>
              </div>
            ) : (
              messages.map((msg) => <MessageBubble key={msg.id} message={msg} />)
            )}
            <div ref={bottomRef} />
          </div>
        </div>

        <footer className="border-t border-slate-800 p-4">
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
              className="max-h-40 min-h-[44px] flex-1 resize-none rounded-xl border border-slate-800 bg-slate-900 px-4 py-2.5 text-sm text-slate-100 placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
            />
            {isStreaming ? (
              <button
                type="button"
                onClick={handleStop}
                className="flex h-11 items-center gap-2 rounded-xl bg-rose-600 px-4 text-sm font-medium text-white transition hover:bg-rose-500"
              >
                <Square className="h-4 w-4" />
                Stop
              </button>
            ) : (
              <button
                type="button"
                onClick={() => void handleSend()}
                disabled={!input.trim()}
                className="flex h-11 items-center gap-2 rounded-xl bg-indigo-600 px-4 text-sm font-medium text-white transition hover:bg-indigo-500 disabled:cursor-not-allowed disabled:opacity-40"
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
