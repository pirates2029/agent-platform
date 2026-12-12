import { AlertTriangle, CheckCircle2, Loader2, XCircle } from 'lucide-react';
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
      ? 'border-amber-300 bg-yellow-100 text-amber-800'
      : stepStatus.status === 'DONE' || stepStatus.status === 'READY'
      ? 'border-lime-300 bg-lime-100 text-lime-800'
      : stepStatus.status === 'UNAVAILABLE'
      ? 'border-amber-300 bg-amber-50 text-amber-800'
      : 'border-rose-300 bg-rose-50 text-rose-700';

  return (
    <div
      className={`inline-flex items-center gap-2 rounded-full border px-3 py-1 text-xs font-medium ${styles}`}
    >
      {stepStatus.status === 'RUNNING' && (
        <Loader2 className="h-3.5 w-3.5 animate-spin" />
      )}
      {(stepStatus.status === 'DONE' || stepStatus.status === 'READY') && (
        <CheckCircle2 className="h-3.5 w-3.5" />
      )}
      {stepStatus.status === 'UNAVAILABLE' && <AlertTriangle className="h-3.5 w-3.5" />}
      {stepStatus.status === 'FAILED' && <XCircle className="h-3.5 w-3.5" />}
      <span>{stepStatus.label}</span>
    </div>
  );
}
