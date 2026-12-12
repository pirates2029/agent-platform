import { CheckCircle2, Loader2, XCircle } from 'lucide-react';
import type { StepStatusState } from '../types/chat';

interface StatusPillProps {
  stepStatus: StepStatusState | null;
}

export function StatusPill({ stepStatus }: StatusPillProps) {
  if (!stepStatus) {
    return null;
  }

  const styles =
    stepStatus.status === 'RUNNING'
      ? 'border-sky-500/40 bg-sky-500/10 text-sky-300'
      : stepStatus.status === 'DONE'
      ? 'border-emerald-500/40 bg-emerald-500/10 text-emerald-300'
      : 'border-rose-500/40 bg-rose-500/10 text-rose-300';

  return (
    <div
      className={`inline-flex items-center gap-2 rounded-full border px-3 py-1 text-xs font-medium ${styles}`}
    >
      {stepStatus.status === 'RUNNING' && (
        <Loader2 className="h-3.5 w-3.5 animate-spin" />
      )}
      {stepStatus.status === 'DONE' && <CheckCircle2 className="h-3.5 w-3.5" />}
      {stepStatus.status === 'FAILED' && <XCircle className="h-3.5 w-3.5" />}
      <span>{stepStatus.label}</span>
    </div>
  );
}
