import type { Handling, RuleStatus, ServiceHealth } from '../api/adminTypes';
import type { StepState } from './saga';

/** Services in the order a request meets them: edge, identity, then the saga, then the observer. */
const PIPELINE = ['gateway', 'auth', 'order', 'inventory', 'payment', 'notification', 'admin'];

export function inPipelineOrder(services: ServiceHealth[]): ServiceHealth[] {
  const rank = (name: string) => {
    const i = PIPELINE.indexOf(name);
    return i === -1 ? PIPELINE.length : i;
  };
  return [...services].sort((a, b) => rank(a.name) - rank(b.name) || a.name.localeCompare(b.name));
}

const SERVICE_NAMES: Record<string, string> = {
  gateway: 'Gateway',
  auth: 'Auth',
  order: 'Order',
  inventory: 'Inventory',
  payment: 'Payment',
  notification: 'Notification',
  admin: 'Admin',
};

export function serviceName(name: string): string {
  return SERVICE_NAMES[name] ?? name;
}

/** Whole seconds under 2 minutes ("47 s"), then minutes ("3 min"), then hours. */
export function formatAge(seconds: number): string {
  const s = Math.max(0, Math.floor(seconds));
  if (s < 120) return `${s} s`;
  if (s < 7200) return `${Math.floor(s / 60)} min`;
  return `${Math.floor(s / 3600)} h`;
}

/** Seconds between two server instants, so ages never depend on this browser's clock. */
export function secondsBetween(fromIso: string, toIso: string): number {
  return (Date.parse(toIso) - Date.parse(fromIso)) / 1000;
}

/** "+0.42 s" after the first event of a trace. */
export function formatOffset(ms: number): string {
  if (ms < 0) return `−${(Math.abs(ms) / 1000).toFixed(2)} s`;
  if (ms < 60_000) return `+${(ms / 1000).toFixed(2)} s`;
  return `+${Math.floor(ms / 60_000)} min ${String(Math.floor((ms % 60_000) / 1000)).padStart(2, '0')} s`;
}

export function ruleMark(status: RuleStatus): StepState {
  return status === 'OK' ? 'done' : status === 'VIOLATED' ? 'failed' : 'unknown';
}

export function handlingMark(status: Handling): StepState {
  return status === 'HANDLED' ? 'done' : status === 'NOT_YET' ? 'waiting' : 'unknown';
}

/** The report's one-word verdict: a rule that could not be checked never reads as "consistent". */
export function verdict(rules: { status: RuleStatus }[]): { word: string; tone: 'ok' | 'bad' | 'unknown' } {
  if (rules.some((r) => r.status === 'VIOLATED')) return { word: 'Inconsistent', tone: 'bad' };
  if (rules.some((r) => r.status === 'UNKNOWN')) return { word: 'Cannot tell', tone: 'unknown' };
  return { word: 'Consistent', tone: 'ok' };
}

/** "OrderCreated" → "Order created": event types read as phrases on the trace. */
export function eventPhrase(type: string | null): string {
  if (!type) return 'Unreadable record';
  const words = type.replace(/([a-z])([A-Z])/g, '$1 $2').toLowerCase();
  return words.charAt(0).toUpperCase() + words.slice(1);
}

export function shortId(id: string): string {
  return id.slice(0, 8);
}

/** Sign-up accounts have UUID ids: show the first 8 characters (full id in the title), demo ids as they are. */
export function shortCustomer(id: string): string {
  return /^[0-9a-f]{8}-[0-9a-f]{4}-/i.test(id) ? `${id.slice(0, 8)}…` : id;
}

const ADMIN_REASONS: Record<string, string> = {
  OUT_OF_STOCK: 'out of stock',
  PAYMENT_FAILED: 'payment failed',
  TIMEOUT: 'timed out',
  CANCELLED_BY_CUSTOMER: 'by the customer',
};

/** Cancel reasons in the operator's voice (the shop says "cancelled by you"). */
export function adminReason(reason: string | null): string | null {
  return reason ? (ADMIN_REASONS[reason] ?? reason.toLowerCase().replace(/_/g, ' ')) : null;
}
