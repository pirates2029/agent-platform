import { MessageSquare, Plus, Trash2 } from 'lucide-react';
import type { ConversationMeta } from '../types/chat';

interface SidebarProps {
  conversations: ConversationMeta[];
  activeId: string;
  onSelect: (id: string) => void;
  onNewChat: () => void;
  onDelete: (id: string) => void;
}

export function Sidebar({
  conversations,
  activeId,
  onSelect,
  onNewChat,
  onDelete,
}: SidebarProps) {
  return (
    <aside className="flex w-72 shrink-0 flex-col border-r border-yellow-200 bg-yellow-100/60">
      <div className="border-b border-yellow-200 p-4">
        <div className="mb-3 flex items-center justify-between">
          <div>
            <h1 className="text-sm font-semibold tracking-wide text-stone-900">
              Agent Platform
            </h1>
            <p className="text-xs text-amber-800/75">Phase 1 · SSE + ChatMemory</p>
          </div>
          <span className="rounded-full border border-lime-300 bg-lime-100 px-2 py-0.5 text-[11px] font-medium text-lime-800">
            v0.1
          </span>
        </div>
        <button
          type="button"
          onClick={onNewChat}
          className="flex w-full items-center justify-center gap-2 rounded-lg bg-yellow-400 px-3 py-2 text-sm font-semibold text-stone-950 shadow-sm transition hover:bg-yellow-300"
        >
          <Plus className="h-4 w-4" />
          New Chat
        </button>
      </div>

      <div className="flex-1 overflow-y-auto p-2 space-y-1">
        {conversations.map((conv) => {
          const isActive = conv.id === activeId;
          return (
            <div
              key={conv.id}
              className={`group flex items-center justify-between rounded-lg px-3 py-2 text-sm transition cursor-pointer ${
                isActive
                  ? 'bg-white text-stone-900 font-medium shadow-sm ring-1 ring-yellow-300'
                  : 'text-stone-700 hover:bg-yellow-200/60 hover:text-stone-950'
              }`}
              onClick={() => onSelect(conv.id)}
            >
              <div className="flex min-w-0 items-center gap-2">
                <MessageSquare
                  className={`h-4 w-4 shrink-0 ${
                    isActive ? 'text-amber-500' : 'text-amber-700/50'
                  }`}
                />
                <span className="truncate">{conv.title}</span>
              </div>
              <button
                type="button"
                aria-label="Delete conversation"
                onClick={(e) => {
                  e.stopPropagation();
                  onDelete(conv.id);
                }}
                className="rounded p-1 text-stone-400 opacity-0 transition hover:bg-rose-100 hover:text-rose-600 group-hover:opacity-100"
              >
                <Trash2 className="h-3.5 w-3.5" />
              </button>
            </div>
          );
        })}
      </div>
    </aside>
  );
}
