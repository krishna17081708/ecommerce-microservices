import { ApiError, NetworkError } from '../api/client';

/** Error text that names the problem and the way out, plus the correlation id to find it in the logs. */
export function describeError(error: Error, context: 'order' | 'load' | 'auth' = 'load'): { title: string; body: string } {
  if (error instanceof NetworkError) {
    return {
      title: 'The gateway is not answering',
      body: 'Check that the backend is running (gateway on port 8080), then try again.',
    };
  }
  if (error instanceof ApiError) {
    switch (error.status) {
      case 400:
        return { title: 'The request was not accepted', body: error.detail ?? 'Some input was invalid.' };
      case 401:
        return context === 'auth'
          ? { title: 'Wrong email or password', body: error.detail ?? 'Check both and try again.' }
          : { title: 'Your session ended', body: 'Log in again to continue.' };
      case 403:
        return { title: 'Admins only', body: 'This needs an account with the admin role.' };
      case 404:
        return { title: 'Not found', body: error.detail ?? 'It does not exist, or it belongs to another account.' };
      case 409:
        return { title: 'That email already has an account', body: 'Log in instead, or use another email.' };
      case 422:
        return { title: 'Some products no longer exist', body: error.detail ?? 'Refresh the catalogue and try again.' };
      case 429:
        return {
          title: 'Too many requests',
          body: `The gateway’s rate limit kicked in. Wait ${error.retryAfterSeconds ?? 1} s and try again.`,
        };
      case 503:
        return context === 'order'
          ? { title: 'Products can’t be checked right now', body: 'The Inventory service is not answering, so no order was created. Retry in a moment.' }
          : { title: 'A service is unavailable', body: error.detail ?? 'Retry in a moment.' };
      default:
        if (error.status >= 500) {
          return { title: 'Something failed on the server', body: error.detail ?? `HTTP ${error.status}. Retry in a moment.` };
        }
        return { title: error.title, body: error.detail ?? `HTTP ${error.status}` };
    }
  }
  return { title: 'Something went wrong', body: error.message };
}
