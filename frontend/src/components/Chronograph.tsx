import { useEffect, useState } from 'react';
import { formatElapsed } from '../domain/time';
import { usePrefersReducedMotion } from '../hooks/usePrefersReducedMotion';

/**
 * The order page's stopwatch: a one-pixel 60-second track, a blued-steel hand that sweeps while the
 * order is PENDING and stops when it settles. Marks sit on the track at the moments this browser
 * observed them, outside the hand's reach so a stopped hand never covers the outcome mark.
 * With reduced motion the hand does not sweep; it is drawn once, at the final time.
 * `compact` is the small dial used beside the status word on narrow screens and in the catalogue slip.
 */
export interface ChronoMark {
  atMs: number; // since start
  label: string;
  tone: 'ink' | 'ok' | 'bad';
}

export function Chronograph({
  startMs,
  stopMs,
  marks,
  label,
  compact = false,
}: {
  startMs: number;
  stopMs: number | null;
  marks: ChronoMark[];
  label: string;
  compact?: boolean;
}) {
  const reduced = usePrefersReducedMotion();
  const [now, setNow] = useState(() => Date.now());

  useEffect(() => {
    if (stopMs !== null) return;
    let frame = 0;
    let last = 0;
    const tick = (t: number) => {
      // ~20 updates a second is smooth for a seconds hand and cheap to render.
      if (t - last > 50) {
        last = t;
        setNow(Date.now());
      }
      frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [stopMs]);

  const elapsed = Math.max(0, (stopMs ?? now) - startMs);
  const running = stopMs === null;
  const handMs = reduced && running ? 0 : elapsed;
  const angle = ((handMs % 60_000) / 60_000) * 360;
  // Marks sit beyond the hand's tip so a stopped hand never hides the outcome. The compact dial is ~88px
  // wide, so its marks are drawn larger (and its hand shorter) to stay legible.
  const handReach = compact ? 76 : 88;
  const markR = compact ? 89 : 95;
  const markSize = compact ? 8 : 3.5;

  const ticks = Array.from({ length: 60 }, (_, i) => {
    const major = i % 5 === 0;
    const a = (i / 60) * Math.PI * 2;
    const r1 = 90;
    const r2 = major ? 80 : 85;
    return (
      <line
        key={i}
        x1={100 + r1 * Math.sin(a)}
        y1={100 - r1 * Math.cos(a)}
        x2={100 + r2 * Math.sin(a)}
        y2={100 - r2 * Math.cos(a)}
        className={major ? 'chrono__tick chrono__tick--major' : 'chrono__tick'}
      />
    );
  });

  return (
    <figure className={`chrono${running ? ' chrono--running' : ''}${compact ? ' chrono--compact' : ''}`}>
      <svg viewBox="0 0 200 200" className="chrono__dial" role="img" aria-label={`${label}: ${formatElapsed(elapsed)}`}>
        <circle cx="100" cy="100" r="99" className="chrono__rim" />
        {ticks}
        {marks.map((m) => {
          const a = ((m.atMs % 60_000) / 60_000) * Math.PI * 2;
          return <circle key={m.label} cx={100 + markR * Math.sin(a)} cy={100 - markR * Math.cos(a)} r={markSize} className={`chrono__mark chrono__mark--${m.tone}`} />;
        })}
        <g className="chrono__hand" style={{ transform: `rotate(${angle}deg)` }}>
          <line x1="100" y1="118" x2="100" y2={100 - handReach} />
          <line x1="100" y1="108" x2="100" y2="124" className="chrono__counterweight" />
        </g>
        <circle cx="100" cy="100" r="4" className="chrono__pin" />
      </svg>
      <figcaption className="chrono__readout">
        <span className="chrono__time" aria-hidden="true">
          {formatElapsed(elapsed)}
        </span>
        <span className="chrono__label">{label}</span>
      </figcaption>
    </figure>
  );
}
