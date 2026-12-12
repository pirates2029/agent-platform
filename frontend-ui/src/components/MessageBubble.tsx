import { Bot, User } from 'lucide-react';
import type { Components } from 'react-markdown';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import type { ChatMessage } from '../types/chat';

interface MessageBubbleProps {
  message: ChatMessage;
}

const markdownComponents: Components = {
  h1: ({ children }) => (
    <h1 className="mt-4 mb-2 text-lg font-semibold text-stone-950 first:mt-0">
      {children}
    </h1>
  ),
  h2: ({ children }) => (
    <h2 className="mt-3.5 mb-1.5 text-base font-semibold text-stone-950 first:mt-0">
      {children}
    </h2>
  ),
  h3: ({ children }) => (
    <h3 className="mt-3 mb-1.5 text-sm font-semibold text-stone-900 first:mt-0">
      {children}
    </h3>
  ),
  h4: ({ children }) => (
    <h4 className="mt-2.5 mb-1 text-sm font-medium text-stone-900 first:mt-0">
      {children}
    </h4>
  ),
  p: ({ children }) => (
    <p className="my-2 leading-relaxed first:mt-0 last:mb-0">{children}</p>
  ),
  ul: ({ children }) => (
    <ul className="my-2 list-disc space-y-1 pl-5 first:mt-0 last:mb-0">
      {children}
    </ul>
  ),
  ol: ({ children }) => (
    <ol className="my-2 list-decimal space-y-1 pl-5 first:mt-0 last:mb-0">
      {children}
    </ol>
  ),
  li: ({ children }) => (
    <li className="leading-relaxed [&>p]:my-0.5">{children}</li>
  ),
  strong: ({ children }) => (
    <strong className="font-semibold text-stone-950">{children}</strong>
  ),
  a: ({ href, children }) => (
    <a
      href={href}
      target="_blank"
      rel="noopener noreferrer"
      className="font-medium text-amber-700 underline decoration-amber-400 underline-offset-2 hover:text-amber-800"
    >
      {children}
    </a>
  ),
  blockquote: ({ children }) => (
    <blockquote className="my-2.5 rounded-r-lg border-l-4 border-yellow-400 bg-yellow-50 px-3 py-1.5 text-stone-700 italic first:mt-0 last:mb-0">
      {children}
    </blockquote>
  ),
  pre: ({ children }) => (
    <pre className="my-2.5 overflow-x-auto rounded-xl border border-yellow-200 bg-stone-900 p-3 font-mono text-xs leading-relaxed text-yellow-50 first:mt-0 last:mb-0 [&_code]:border-0 [&_code]:bg-transparent [&_code]:p-0 [&_code]:text-inherit">
      {children}
    </pre>
  ),
  code: ({ children }) => (
    <code className="rounded border border-yellow-200/80 bg-yellow-100 px-1.5 py-0.5 font-mono text-[13px] text-amber-950">
      {children}
    </code>
  ),
  table: ({ children }) => (
    <div className="my-2.5 overflow-x-auto rounded-lg border border-yellow-200 first:mt-0 last:mb-0">
      <table className="w-full border-collapse text-left text-xs">
        {children}
      </table>
    </div>
  ),
  thead: ({ children }) => (
    <thead className="bg-yellow-100/80 text-stone-900">{children}</thead>
  ),
  th: ({ children }) => (
    <th className="border-b border-yellow-200 px-3 py-2 font-semibold">
      {children}
    </th>
  ),
  td: ({ children }) => (
    <td className="border-b border-yellow-100 px-3 py-2">{children}</td>
  ),
  hr: () => <hr className="my-3 border-yellow-200" />,
};

export function MessageBubble({ message }: MessageBubbleProps) {
  const isUser = message.role === 'user';

  return (
    <div className={`flex gap-3 ${isUser ? 'justify-end' : 'justify-start'}`}>
      {!isUser && (
        <div className="mt-1 flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-yellow-200/80 text-amber-700 ring-1 ring-yellow-300">
          <Bot className="h-4 w-4" />
        </div>
      )}

      <div
        className={`max-w-[78%] rounded-2xl px-4 py-3 text-sm leading-relaxed break-words ${
          isUser
            ? 'whitespace-pre-wrap bg-yellow-400 text-stone-950 shadow-sm'
            : message.error
            ? 'whitespace-pre-wrap border border-rose-200 bg-rose-50 text-rose-800'
            : 'border border-yellow-200 bg-white text-stone-800 shadow-sm'
        }`}
      >
        {isUser || message.error ? (
          message.content
        ) : (
          <ReactMarkdown
            remarkPlugins={[remarkGfm]}
            components={markdownComponents}
          >
            {message.content}
          </ReactMarkdown>
        )}
        {message.isStreaming && (
          <span className="mt-1 inline-block h-4 w-1.5 animate-pulse rounded-sm bg-amber-500 align-middle" />
        )}
      </div>

      {isUser && (
        <div className="mt-1 flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-amber-100 text-amber-800 ring-1 ring-amber-200">
          <User className="h-4 w-4" />
        </div>
      )}
    </div>
  );
}
