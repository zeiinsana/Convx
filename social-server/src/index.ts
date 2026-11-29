/**
 * Convx Social — Cloudflare Worker router.
 *
 * Friends, invites to a listening party, and chat. The Worker is stateless: it authenticates the
 * caller, then hands the request to the one Durable Object that owns the data. Only an explicit
 * allow-list of paths reaches a user object, so `/internal/*` routes are never reachable from outside.
 *
 * Identity is anonymous: registering returns `userId.secret`, which the app keeps and sends as a
 * Bearer token. Nothing here knows the person's real account.
 */

import { ChatDO } from './chat';
import { DirectoryDO } from './directory';
import { UserDO } from './user';
import { MAX_NAME, clean, cleanUrl, fail, friendCode, json, normaliseCode, randomHex, sha256Hex } from './util';

export { ChatDO, DirectoryDO, UserDO };

export interface Env {
  USER: DurableObjectNamespace;
  CHAT: DurableObjectNamespace;
  DIRECTORY: DurableObjectNamespace;
  MAX_FRIENDS: string;
}

const USER_ID = /^[0-9a-f-]{36}$/;
const PARTY_CHAT_TTL_MS = 24 * 60 * 60 * 1000;

/** Public path -> the user-object path it maps to. Anything not listed is a 404. */
const USER_ROUTES: Record<string, string> = {
  'GET /api/sync': '/sync',
  'PATCH /api/me': '/me',
  'POST /api/me/delete': '/me/delete',
  'POST /api/friends/request': '/friends/request',
  'POST /api/friends/accept': '/friends/accept',
  'POST /api/friends/decline': '/friends/decline',
  'POST /api/friends/cancel': '/friends/cancel',
  'POST /api/friends/remove': '/friends/remove',
  'POST /api/invites': '/invites',
  'POST /api/invites/dismiss': '/invites/dismiss',
  'POST /api/chat/send': '/chat/send',
  'GET /api/chat/history': '/chat/history',
  'POST /api/chat/read': '/chat/read',
  'GET /ws': '/ws',
};

function credentials(request: Request): { userId: string; secret: string } | null {
  const header = request.headers.get('Authorization') ?? '';
  const token = header.startsWith('Bearer ') ? header.slice(7).trim() : '';
  const dot = token.indexOf('.');
  if (dot < 0) return null;
  const userId = token.slice(0, dot);
  const secret = token.slice(dot + 1);
  return USER_ID.test(userId) && secret.length >= 16 && secret.length <= 128 ? { userId, secret } : null;
}

function userStub(env: Env, userId: string): DurableObjectStub {
  return env.USER.get(env.USER.idFromName(userId));
}

async function register(request: Request, env: Env): Promise<Response> {
  const directory = env.DIRECTORY.get(env.DIRECTORY.idFromName('directory'));
  const ip = request.headers.get('CF-Connecting-IP') ?? 'unknown';
  const throttle = await directory.fetch('https://do.invalid/throttle', { method: 'POST', body: JSON.stringify({ ip }) });
  if (!throttle.ok) return throttle;

  const body = (await request.json().catch(() => ({}))) as Record<string, unknown>;
  const userId = crypto.randomUUID();
  const secret = randomHex(24);

  let code = '';
  for (let attempt = 0; attempt < 6; attempt++) {
    const candidate = friendCode();
    const claim = await directory.fetch('https://do.invalid/claim', {
      method: 'POST',
      body: JSON.stringify({ code: candidate, userId }),
    });
    if (claim.ok) {
      code = candidate;
      break;
    }
  }
  if (!code) return fail('busy', 'Could not allocate a friend code, try again', 503);

  const init = await userStub(env, userId).fetch('https://do.invalid/internal/init', {
    method: 'POST',
    body: JSON.stringify({
      userId,
      name: clean(body.displayName, MAX_NAME),
      avatar: cleanUrl(body.avatarUrl),
      code,
      secretHash: await sha256Hex(secret),
    }),
  });
  if (!init.ok) return init;
  return json({ userId, token: `${userId}.${secret}`, friendCode: code }, 201);
}

async function partyChat(request: Request, env: Env, url: URL, auth: { userId: string; secret: string }): Promise<Response> {
  const match = url.pathname.match(/^\/(?:api|ws)\/party\/([^/]+)(?:\/chat)?$/);
  const code = normaliseCode(match?.[1]);
  if (code.length < 4 || code.length > 12) return fail('invalid_code', 'That is not a party code', 400);

  // Who is asking comes from their own object, never from anything the client claims.
  const who = await userStub(env, auth.userId).fetch('https://do.invalid/whoami', { headers: { 'x-secret': auth.secret } });
  if (!who.ok) return who;
  const me = (await who.json()) as { id: string; name: string };
  const chat = env.CHAT.get(env.CHAT.idFromName(`party:${code}`));

  if (url.pathname.startsWith('/ws/')) {
    const headers = new Headers(request.headers);
    headers.set('x-user-id', me.id);
    headers.set('x-user-name', me.name);
    return chat.fetch(new Request('https://do.invalid/ws', { headers }));
  }
  if (request.method === 'GET') {
    const query = new URLSearchParams({ after: url.searchParams.get('after') ?? '0', limit: url.searchParams.get('limit') ?? '100' });
    return chat.fetch(`https://do.invalid/history?${query}`);
  }
  if (request.method === 'POST') {
    const body = (await request.json().catch(() => ({}))) as { text?: string };
    return chat.fetch('https://do.invalid/append', {
      method: 'POST',
      body: JSON.stringify({ sender: me.id, name: me.name, text: body.text ?? '', expireMs: PARTY_CHAT_TTL_MS }),
    });
  }
  return fail('not_found', 'Unknown route', 404);
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const route = `${request.method} ${url.pathname}`;

    if (route === 'GET /health') return json({ ok: true });
    if (route === 'GET /') return json({ service: 'convx-social', ok: true });
    if (route === 'POST /api/register') return register(request, env);

    const auth = credentials(request);
    if (!auth) return fail('unauthorized', 'Sign in again', 401);

    if (/^\/(?:api|ws)\/party\//.test(url.pathname)) return partyChat(request, env, url, auth);

    const target = USER_ROUTES[route];
    if (!target) return fail('not_found', 'Unknown route', 404);

    const headers = new Headers(request.headers);
    headers.set('x-secret', auth.secret);
    headers.delete('Authorization');
    const forwarded = new Request(`https://do.invalid${target}${url.search}`, {
      method: request.method,
      headers,
      body: request.method === 'GET' || request.method === 'HEAD' ? undefined : request.body,
    });
    return userStub(env, auth.userId).fetch(forwarded);
  },
} satisfies ExportedHandler<Env>;
