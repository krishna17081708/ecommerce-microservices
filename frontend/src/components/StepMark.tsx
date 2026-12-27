import type { StepState } from '../domain/saga';

/**
 * One mark in a fixed cell, so a step's state reads by shape, not only by colour:
 * filled = done, hollow = waiting, struck = failed, half = done then undone (compensation),
 * dash = skipped, dotted ring = not known.
 */
const NAMES: Record<StepState, string> = {
  done: 'done',
  failed: 'failed',
  compensated: 'done, then undone',
  skipped: 'skipped',
  waiting: 'waiting',
  unknown: 'not known',
};

export function StepMark({ state }: { state: StepState }) {
  return (
    <span className={`step-mark step-mark--${state}`}>
      <svg viewBox="0 0 24 24" width="24" height="24" aria-hidden="true" focusable="false">
        {state === 'done' && <circle cx="12" cy="12" r="8" className="step-mark__fill" />}
        {state === 'waiting' && <circle cx="12" cy="12" r="7.5" className="step-mark__ring" />}
        {state === 'failed' && (
          <>
            <circle cx="12" cy="12" r="7.5" className="step-mark__ring" />
            <line x1="5" y1="19" x2="19" y2="5" className="step-mark__strike" />
          </>
        )}
        {state === 'compensated' && (
          <>
            <circle cx="12" cy="12" r="7.5" className="step-mark__ring" />
            <path d="M12 4.5a7.5 7.5 0 0 0 0 15z" className="step-mark__fill" />
          </>
        )}
        {state === 'skipped' && <line x1="6" y1="12" x2="18" y2="12" className="step-mark__strike" />}
        {state === 'unknown' && <circle cx="12" cy="12" r="7.5" className="step-mark__ring step-mark__ring--dotted" />}
      </svg>
      <span className="visually-hidden">{NAMES[state]}: </span>
    </span>
  );
}
