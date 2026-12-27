import type { WithTrace } from './types';

/**
 * The one place that talks HTTP. Every call goes to the gateway (never a service's own port);
 * the gateway checks the token, sets the identity headers and routes the request.
 */
export const API_BASE_URL: string = import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080';

/**
 * An HTTP error, built from the RFC 9457 ProblemDetail body the services return
 * ({type, title, status, detail, instance, ...}). `retryAfterSeconds` comes from the
 * gateway's 429 response; `correlationId` lets the user find the failed request in the logs.
 */
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly detail: string | null;
  readonly retryAfterSeconds: number | null;
  readonly correlationId: string | null;
  readonly body: Record<string, unknown> | null;

  constructor(init: {
    status: number;
    title: string;
    detail: string | null;
    retryAfterSeconds: number | null;
    correlationId: string | null;
    body: Record<string, unknown> | null;
  }) {
    super(init.detail ?? init.title);
    this.name = 'ApiError';
    this.status = init.status;
    this.title = init.title;
    this.detail = init.detail;
    this.retryAfterSeconds = init.retryAfterSeconds;
    this.correlationId = init.correlationId;
    this.body = init.body;
  }
}

/** Thrown when the gateway could not be reached at all (server down, CORS refused, offline). */
export class NetworkError extends Error {
  constructor(cause: unknown) {
    super('Could not reach the Concord gateway at ' + API_BASE_URL + '.');
    this.name = 'NetworkError';
    this.cause = cause;
  }
}

type UnauthorizedListener = () => void;
let onUnauthorized: UnauthorizedListener | null = null;

/** The auth layer registers this so any 401 (expired or missing token) sends the user back to log in. */
export function setUnauthorizedListener(listener: UnauthorizedListener | null): void {
  onUnauthorized = listener;
}

export interface RequestOptions {
  method?: 'GET' | 'POST';
  token?: string | null;
  body?: unknown;
  signal?: AbortSignal;
}

export async function request<T>(path: string, options: RequestOptions = {}): Promise<WithTrace<T>> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (options.body !== undefined) headers['Content-Type'] = 'application/json';
  if (options.token) headers.Authorization = `Bearer ${options.token}`;

  let response: Response;
  try {
    response = await fetch(API_BASE_URL + path, {
      method: options.method ?? 'GET',
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
      signal: options.signal,
    });
  } catch (cause) {
    if (cause instanceof DOMException && cause.name === 'AbortError') throw cause;
    throw new NetworkError(cause);
  }

  // The gateway and the service behind it both set X-Correlation-Id, and fetch joins repeated headers
  // with ", ". Both carry the same id, so take the first.
  const correlationId = response.headers.get('X-Correlation-Id')?.split(',')[0].trim() || null;
  const text = await response.text();
  const json: unknown = text ? safeParse(text) : null;

  if (!response.ok) {
    const body = json && typeof json === 'object' ? (json as Record<string, unknown>) : null;
    const retryAfter = response.headers.get('Retry-After');
    const error = new ApiError({
      status: response.status,
      title: typeof body?.title === 'string' ? body.title : response.statusText || `HTTP ${response.status}`,
      detail: typeof body?.detail === 'string' ? body.detail : null,
      retryAfterSeconds: retryAfter !== null && /^\d+$/.test(retryAfter) ? Number(retryAfter) : null,
      correlationId,
      body,
    });
    // Only a request that carried a token can have "expired"; a failed log-in is also a 401 but
    // must stay on the log-in form with its message.
    if (response.status === 401 && options.token && onUnauthorized) onUnauthorized();
    throw error;
  }
  return { data: json as T, correlationId };
}

function safeParse(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}
