/**
 * Reads (does NOT verify) the payload of a JWT. The browser cannot verify the signature in any way
 * that matters: the gateway does that on every request. We only read `sub` and `exp` to show who is
 * logged in and to drop the token when it expires, instead of waiting for the next 401.
 */
export interface TokenClaims {
  sub: string;
  exp: number; // seconds since epoch
  role?: string;
}

export function readClaims(token: string): TokenClaims | null {
  const parts = token.split('.');
  if (parts.length !== 3) return null;
  try {
    const base64 = parts[1].replace(/-/g, '+').replace(/_/g, '/');
    const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4);
    const json = new TextDecoder().decode(Uint8Array.from(atob(padded), (c) => c.charCodeAt(0)));
    const claims = JSON.parse(json) as Partial<TokenClaims>;
    if (typeof claims.sub !== 'string' || typeof claims.exp !== 'number') return null;
    return { sub: claims.sub, exp: claims.exp, role: claims.role };
  } catch {
    return null;
  }
}

export function isExpired(claims: TokenClaims, nowMs: number = Date.now()): boolean {
  return claims.exp * 1000 <= nowMs;
}
