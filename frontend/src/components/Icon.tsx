/** A handful of line icons drawn on one 20px grid with one stroke weight, so they match each other. */
type Name = 'plus' | 'minus' | 'copy' | 'check' | 'arrow-right' | 'cross' | 'dash';

const paths: Record<Name, string> = {
  plus: 'M10 4v12M4 10h12',
  minus: 'M4 10h12',
  copy: 'M7 7h9v9H7zM4 13V4h9',
  check: 'M4 10.5l4 4 8-9',
  'arrow-right': 'M4 10h12M11 5l5 5-5 5',
  cross: 'M5 5l10 10M15 5L5 15',
  dash: 'M6 10h8',
};

export function Icon({ name, size = 18 }: { name: Name; size?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 20 20"
      fill="none"
      stroke="currentColor"
      strokeWidth={1.6}
      strokeLinecap="square"
      strokeLinejoin="miter"
      aria-hidden="true"
      focusable="false"
    >
      <path d={paths[name]} />
    </svg>
  );
}
