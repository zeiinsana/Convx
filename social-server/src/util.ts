export function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
}

/** Errors always carry a stable machine `error` code plus a human `message`, mirroring the party server. */
export function fail(error: string, message: string, status: number): Response {
  return json({ error, message }, status);
}

export function randomHex(bytes: number): string {
  const buf = new Uint8Array(bytes);
  crypto.getRandomValues(buf);
  return [...buf].map((b) => b.toString(16).padStart(2, '0')).join('');
}

export async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

/** Comparison that does not return early, so response time does not leak how much of a secret matched. */
export function constantTimeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

export function clean(text: unknown, max: number): string {
  return typeof text === 'string' ? text.replace(/[\u0000-\u001f\u007f]/g, ' ').trim().slice(0, max) : '';
}

export function cleanUrl(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const v = value.trim();
  return /^https:\/\/[^\s]{1,300}$/.test(v) ? v : null;
}

// No 0/O, no 1/I/L: these codes are read aloud and typed by hand.
export const CODE_ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
export const FRIEND_CODE_LENGTH = 8;

export function friendCode(): string {
  const bytes = new Uint8Array(FRIEND_CODE_LENGTH);
  crypto.getRandomValues(bytes);
  let out = '';
  for (const b of bytes) out += CODE_ALPHABET[b % CODE_ALPHABET.length];
  return out;
}

/** What a person typed or pasted, reduced to a code: spaces, dashes and case do not matter. */
export function normaliseCode(text: unknown): string {
  return typeof text === 'string' ? text.toUpperCase().replace(/[^A-Z0-9]/g, '') : '';
}

export const MAX_NAME = 40;
export const MAX_MESSAGE = 500;
export const HISTORY_LIMIT = 200;
export const INVITE_TTL_MS = 30 * 60 * 1000;

export const dmChannel = (a: string, b: string): string => (a < b ? `dm:${a}:${b}` : `dm:${b}:${a}`);
