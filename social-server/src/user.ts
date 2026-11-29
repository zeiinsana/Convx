/**
 * One object per person. It owns that person's profile, friends, pending requests, invites and
 * live sockets, so a friend list never needs a cross-user query: when something about someone
 * changes, their object tells each friend's object (a bounded fan-out, see MAX_FRIENDS).
 *
 * Two kinds of route:
 *   - public routes, reached through the Worker with the caller's secret in `x-secret`;
 *   - `/internal/*` routes, called only by other objects and by the Worker's register flow.
 * The Worker maps an explicit allow-list of public paths, so a client can never reach `/internal/*`.
 *
 * Hibernation: sockets are accepted with ctx.acceptWebSocket() and are never kept in a field.
 * Anything that must survive eviction lives in SQLite.
 */

import { DurableObject } from 'cloudflare:workers';
import type { Env } from './index';
import {
  FRIEND_CODE_LENGTH,
  INVITE_TTL_MS,
  MAX_MESSAGE,
  MAX_NAME,
  clean,
  cleanUrl,
  constantTimeEqual,
  dmChannel,
  fail,
  json,
  normaliseCode,
  sha256Hex,
} from './util';

const MAX_INCOMING_REQUESTS = 50;
const MAX_SOCKETS = 5;

interface MeRow {
  user_id: string;
  name: string;
  avatar: string | null;
  code: string;
  secret_hash: string;
}

interface Person {
  id: string;
  name: string;
  avatar: string | null;
}

export class UserDO extends DurableObject<Env> {
  private readonly sql: SqlStorage;
  private readonly limits = new Map<string, number[]>();

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
  }

  // ---- routing ----------------------------------------------------------------------------

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;

    if (path.startsWith('/internal/')) {
      const body = (await request.json().catch(() => ({}))) as Record<string, any>;
      return this.internal(path, body);
    }

    const me = this.me();
    const secret = request.headers.get('x-secret') ?? '';
    if (!me || !constantTimeEqual(await sha256Hex(secret), me.secret_hash)) {
      return fail('unauthorized', 'Sign in again', 401);
    }

    if (path === '/ws') return this.openSocket(request);

    const body =
      request.method === 'GET' || request.method === 'HEAD'
        ? {}
        : ((await request.json().catch(() => ({}))) as Record<string, any>);

    switch (`${request.method} ${path}`) {
      case 'GET /whoami':
        return json(this.person(me));
      case 'GET /sync':
        return json(this.sync(me));
      case 'PATCH /me':
        return this.updateProfile(me, body);
      case 'POST /me/delete':
        return this.deleteAccount(me);
      case 'POST /friends/request':
        return this.requestFriend(me, body);
      case 'POST /friends/accept':
        return this.acceptRequest(me, String(body.id ?? ''));
      case 'POST /friends/decline':
        return this.dropRequest(me, String(body.id ?? ''), 'in');
      case 'POST /friends/cancel':
        return this.dropRequest(me, String(body.id ?? ''), 'out');
      case 'POST /friends/remove':
        return this.removeFriend(me, String(body.id ?? ''));
      case 'POST /invites':
        return this.sendInvite(me, body);
      case 'POST /invites/dismiss':
        this.sql.exec('DELETE FROM invites WHERE from_id = ?', String(body.id ?? ''));
        return json({ ok: true });
      case 'POST /chat/send':
        return this.sendMessage(me, body);
      case 'GET /chat/history':
        return this.history(me, url.searchParams);
      case 'POST /chat/read':
        this.sql.exec('DELETE FROM unread WHERE friend_id = ?', String(body.id ?? ''));
        return json({ ok: true });
      default:
        return fail('not_found', 'Unknown route', 404);
    }
  }

  private async internal(path: string, body: Record<string, any>): Promise<Response> {
    if (path === '/internal/init') return this.init(body);
    // Everything else needs an account that actually exists, so stray ids never grow state.
    if (!this.me()) return fail('not_found', 'No such user', 404);

    switch (path) {
      case '/internal/request-in':
        return this.receiveRequest(body.from as Person);
      case '/internal/accepted':
        return this.receiveAccepted(body.profile as Person, Boolean(body.online));
      case '/internal/declined':
        this.sql.exec("DELETE FROM requests WHERE id = ? AND direction = 'out'", String(body.id));
        return json({ ok: true });
      case '/internal/cancelled':
        this.sql.exec("DELETE FROM requests WHERE id = ? AND direction = 'in'", String(body.id));
        return json({ ok: true });
      case '/internal/removed':
        this.sql.exec('DELETE FROM friends WHERE id = ?', String(body.id));
        this.sql.exec('DELETE FROM unread WHERE friend_id = ?', String(body.id));
        this.sql.exec('DELETE FROM invites WHERE from_id = ?', String(body.id));
        this.push({ type: 'friend_removed', id: String(body.id) });
        return json({ ok: true });
      case '/internal/profile':
        return this.receiveProfile(body as Person);
      case '/internal/presence':
        return this.receivePresence(String(body.id), Boolean(body.online), Number(body.at) || Date.now());
      case '/internal/invite':
        return this.receiveInvite(body.from as Person, String(body.code), (body.server as string | null) ?? null);
      case '/internal/message':
        return this.receiveMessage(body.from as Person, body.message);
      default:
        return fail('not_found', 'Unknown route', 404);
    }
  }

  // ---- account ----------------------------------------------------------------------------

  private async init(body: Record<string, any>): Promise<Response> {
    if (this.me()) return fail('exists', 'Account already exists', 409);
    this.sql.exec(
      'CREATE TABLE IF NOT EXISTS me (k INTEGER PRIMARY KEY CHECK (k = 1), user_id TEXT NOT NULL, name TEXT NOT NULL, avatar TEXT, code TEXT NOT NULL, secret_hash TEXT NOT NULL)',
    );
    this.sql.exec(
      'CREATE TABLE IF NOT EXISTS friends (id TEXT PRIMARY KEY, name TEXT NOT NULL, avatar TEXT, online INTEGER NOT NULL DEFAULT 0, last_seen INTEGER NOT NULL DEFAULT 0)',
    );
    this.sql.exec(
      'CREATE TABLE IF NOT EXISTS requests (id TEXT NOT NULL, direction TEXT NOT NULL, name TEXT NOT NULL, avatar TEXT, at INTEGER NOT NULL, PRIMARY KEY (id, direction))',
    );
    this.sql.exec(
      'CREATE TABLE IF NOT EXISTS invites (from_id TEXT PRIMARY KEY, from_name TEXT NOT NULL, from_avatar TEXT, code TEXT NOT NULL, server TEXT, at INTEGER NOT NULL, expires INTEGER NOT NULL)',
    );
    this.sql.exec('CREATE TABLE IF NOT EXISTS unread (friend_id TEXT PRIMARY KEY, n INTEGER NOT NULL)');
    this.sql.exec(
      'INSERT INTO me (k, user_id, name, avatar, code, secret_hash) VALUES (1, ?, ?, ?, ?, ?)',
      String(body.userId),
      clean(body.name, MAX_NAME) || 'Listener',
      cleanUrl(body.avatar),
      String(body.code),
      String(body.secretHash),
    );
    return json({ ok: true });
  }

  private me(): MeRow | null {
    try {
      return (this.sql.exec('SELECT user_id, name, avatar, code, secret_hash FROM me').toArray()[0] as unknown as MeRow) ?? null;
    } catch {
      return null; // The table only exists once an account has been created here.
    }
  }

  private person(me: MeRow): Person {
    return { id: me.user_id, name: me.name, avatar: me.avatar };
  }

  private async updateProfile(me: MeRow, body: Record<string, any>): Promise<Response> {
    const name = clean(body.displayName, MAX_NAME) || me.name;
    const avatar = 'avatarUrl' in body ? cleanUrl(body.avatarUrl) : me.avatar;
    this.sql.exec('UPDATE me SET name = ?, avatar = ?', name, avatar);
    const updated: Person = { id: me.user_id, name, avatar };
    await this.fanOut('/internal/profile', updated);
    return json({ me: { ...updated, friendCode: me.code } });
  }

  private async deleteAccount(me: MeRow): Promise<Response> {
    await this.fanOut('/internal/removed', { id: me.user_id });
    const pending = this.sql.exec('SELECT id, direction FROM requests').toArray();
    await Promise.allSettled(
      pending.map((row) =>
        this.call(String(row.id), row.direction === 'in' ? '/internal/declined' : '/internal/cancelled', { id: me.user_id }),
      ),
    );
    await this.env.DIRECTORY.get(this.env.DIRECTORY.idFromName('directory')).fetch('https://do.invalid/release', {
      method: 'POST',
      body: JSON.stringify({ code: me.code }),
    });
    for (const socket of this.ctx.getWebSockets()) {
      try {
        socket.close(1000, 'account deleted');
      } catch {
        // Already closed.
      }
    }
    await this.ctx.storage.deleteAll();
    return json({ ok: true });
  }

  // ---- sync -------------------------------------------------------------------------------

  private sync(me: MeRow) {
    const now = Date.now();
    this.sql.exec('DELETE FROM invites WHERE expires < ?', now);
    const unread = new Map(this.sql.exec('SELECT friend_id, n FROM unread').toArray().map((r) => [String(r.friend_id), Number(r.n)]));
    const requests = this.sql.exec('SELECT id, direction, name, avatar, at FROM requests ORDER BY at DESC').toArray();
    const asRequest = (r: Record<string, unknown>) => ({ id: r.id, name: r.name, avatarUrl: r.avatar, atMs: r.at });

    return {
      me: { id: me.user_id, name: me.name, avatarUrl: me.avatar, friendCode: me.code },
      friends: this.sql
        .exec('SELECT id, name, avatar, online, last_seen FROM friends ORDER BY name COLLATE NOCASE')
        .toArray()
        .map((f) => ({
          id: f.id,
          name: f.name,
          avatarUrl: f.avatar,
          online: Number(f.online) === 1,
          lastSeenMs: f.last_seen,
          unread: unread.get(String(f.id)) ?? 0,
        })),
      incoming: requests.filter((r) => r.direction === 'in').map(asRequest),
      outgoing: requests.filter((r) => r.direction === 'out').map(asRequest),
      invites: this.sql
        .exec('SELECT from_id, from_name, from_avatar, code, server, at, expires FROM invites ORDER BY at DESC')
        .toArray()
        .map((i) => ({
          fromId: i.from_id,
          fromName: i.from_name,
          fromAvatarUrl: i.from_avatar,
          code: i.code,
          server: i.server,
          atMs: i.at,
          expiresMs: i.expires,
        })),
      serverMs: now,
    };
  }

  // ---- friends ----------------------------------------------------------------------------

  private friendCount(): number {
    return Number(this.sql.exec('SELECT COUNT(*) AS n FROM friends').one().n);
  }

  private isFriend(id: string): boolean {
    return this.sql.exec('SELECT 1 FROM friends WHERE id = ?', id).toArray().length > 0;
  }

  private hasRequest(id: string, direction: 'in' | 'out'): boolean {
    return this.sql.exec('SELECT 1 FROM requests WHERE id = ? AND direction = ?', id, direction).toArray().length > 0;
  }

  private get maxFriends(): number {
    return Number(this.env.MAX_FRIENDS) || 40;
  }

  private async requestFriend(me: MeRow, body: Record<string, any>): Promise<Response> {
    if (!this.allow('request', 10, 60_000)) return fail('rate_limited', 'Slow down a little', 429);
    const code = normaliseCode(body.friendCode);
    if (code.length !== FRIEND_CODE_LENGTH) return fail('invalid_code', 'A friend code has 8 letters and numbers', 400);

    const lookup = await this.env.DIRECTORY.get(this.env.DIRECTORY.idFromName('directory')).fetch('https://do.invalid/lookup', {
      method: 'POST',
      body: JSON.stringify({ code }),
    });
    if (!lookup.ok) return fail('not_found', 'No one has that friend code', 404);
    const targetId = ((await lookup.json()) as { userId: string }).userId;

    if (targetId === me.user_id) return fail('self', 'That is your own code', 400);
    if (this.isFriend(targetId)) return fail('already_friends', 'You are already friends', 409);
    if (this.hasRequest(targetId, 'out')) return fail('already_requested', 'Request already sent', 409);
    if (this.hasRequest(targetId, 'in')) return this.acceptRequest(me, targetId); // they asked first
    if (this.friendCount() >= this.maxFriends) return fail('friend_limit', `You can have up to ${this.maxFriends} friends`, 409);

    const response = await this.call(targetId, '/internal/request-in', { from: this.person(me) });
    if (!response.ok) return response;
    const target = ((await response.json()) as { profile: Person }).profile;
    this.sql.exec(
      "INSERT OR REPLACE INTO requests (id, direction, name, avatar, at) VALUES (?, 'out', ?, ?, ?)",
      target.id,
      target.name,
      target.avatar,
      Date.now(),
    );
    return json({ status: 'requested', to: { id: target.id, name: target.name, avatarUrl: target.avatar } });
  }

  private async receiveRequest(from: Person): Promise<Response> {
    const me = this.me()!;
    if (this.isFriend(from.id)) return fail('already_friends', 'You are already friends', 409);
    const incoming = Number(this.sql.exec("SELECT COUNT(*) AS n FROM requests WHERE direction = 'in'").one().n);
    if (incoming >= MAX_INCOMING_REQUESTS && !this.hasRequest(from.id, 'in')) {
      return fail('inbox_full', 'This person has too many pending requests', 429);
    }
    this.sql.exec(
      "INSERT OR REPLACE INTO requests (id, direction, name, avatar, at) VALUES (?, 'in', ?, ?, ?)",
      from.id,
      clean(from.name, MAX_NAME),
      from.avatar,
      Date.now(),
    );
    this.push({ type: 'friend_request', from: { id: from.id, name: from.name, avatarUrl: from.avatar } });
    return json({ profile: this.person(me) });
  }

  private async acceptRequest(me: MeRow, id: string): Promise<Response> {
    const row = this.sql.exec("SELECT name, avatar FROM requests WHERE id = ? AND direction = 'in'", id).toArray()[0];
    if (!row) return fail('no_request', 'That request is gone', 404);
    if (this.friendCount() >= this.maxFriends) return fail('friend_limit', `You can have up to ${this.maxFriends} friends`, 409);

    const response = await this.call(id, '/internal/accepted', { profile: this.person(me), online: this.online() });
    if (!response.ok && response.status !== 404) return response;
    const theirOnline = response.ok ? Boolean(((await response.json()) as { online: boolean }).online) : false;

    this.sql.exec("DELETE FROM requests WHERE id = ?", id);
    this.sql.exec(
      'INSERT OR REPLACE INTO friends (id, name, avatar, online, last_seen) VALUES (?, ?, ?, ?, ?)',
      id,
      row.name,
      row.avatar,
      theirOnline ? 1 : 0,
      Date.now(),
    );
    return json({ status: 'accepted', friend: { id, name: row.name, avatarUrl: row.avatar, online: theirOnline } });
  }

  private async receiveAccepted(profile: Person, online: boolean): Promise<Response> {
    if (!this.hasRequest(profile.id, 'out') && !this.isFriend(profile.id)) {
      return fail('no_request', 'There was no request', 404);
    }
    this.sql.exec('DELETE FROM requests WHERE id = ?', profile.id);
    this.sql.exec(
      'INSERT OR REPLACE INTO friends (id, name, avatar, online, last_seen) VALUES (?, ?, ?, ?, ?)',
      profile.id,
      clean(profile.name, MAX_NAME),
      profile.avatar,
      online ? 1 : 0,
      Date.now(),
    );
    this.push({ type: 'friend_accepted', friend: { id: profile.id, name: profile.name, avatarUrl: profile.avatar, online } });
    return json({ online: this.online() });
  }

  private async dropRequest(me: MeRow, id: string, direction: 'in' | 'out'): Promise<Response> {
    if (!this.hasRequest(id, direction)) return fail('no_request', 'That request is gone', 404);
    this.sql.exec('DELETE FROM requests WHERE id = ? AND direction = ?', id, direction);
    await this.call(id, direction === 'in' ? '/internal/declined' : '/internal/cancelled', { id: me.user_id });
    return json({ ok: true });
  }

  private async removeFriend(me: MeRow, id: string): Promise<Response> {
    if (!this.isFriend(id)) return fail('not_friends', 'Not in your friends', 404);
    this.sql.exec('DELETE FROM friends WHERE id = ?', id);
    this.sql.exec('DELETE FROM unread WHERE friend_id = ?', id);
    this.sql.exec('DELETE FROM invites WHERE from_id = ?', id);
    await this.call(id, '/internal/removed', { id: me.user_id });
    await this.env.CHAT.get(this.env.CHAT.idFromName(dmChannel(me.user_id, id))).fetch('https://do.invalid/clear', { method: 'POST' });
    return json({ ok: true });
  }

  private receiveProfile(profile: Person): Response {
    const name = clean(profile.name, MAX_NAME);
    this.sql.exec('UPDATE friends SET name = ?, avatar = ? WHERE id = ?', name, profile.avatar, profile.id);
    this.sql.exec('UPDATE requests SET name = ?, avatar = ? WHERE id = ?', name, profile.avatar, profile.id);
    this.push({ type: 'friend_updated', friend: { id: profile.id, name, avatarUrl: profile.avatar } });
    return json({ ok: true });
  }

  private receivePresence(id: string, online: boolean, at: number): Response {
    this.sql.exec('UPDATE friends SET online = ?, last_seen = ? WHERE id = ?', online ? 1 : 0, at, id);
    this.push({ type: 'presence', id, online, lastSeenMs: at });
    return json({ ok: true });
  }

  // ---- invites ----------------------------------------------------------------------------

  private async sendInvite(me: MeRow, body: Record<string, any>): Promise<Response> {
    const friendId = String(body.friendId ?? '');
    if (!this.isFriend(friendId)) return fail('not_friends', 'You can only invite friends', 403);
    const code = normaliseCode(body.code);
    if (code.length < 4 || code.length > 12) return fail('invalid_code', 'That is not a party code', 400);
    if (!this.allow(`invite:${friendId}`, 1, 10_000)) return fail('rate_limited', 'Invite already sent, wait a moment', 429);

    const response = await this.call(friendId, '/internal/invite', {
      from: this.person(me),
      code,
      server: cleanUrl(body.server),
    });
    if (!response.ok) return response;
    return json({ status: 'sent', delivered: Boolean(((await response.json()) as { delivered: boolean }).delivered) });
  }

  private receiveInvite(from: Person, code: string, server: string | null): Response {
    if (!this.isFriend(from.id)) return fail('not_friends', 'Not friends', 403);
    const now = Date.now();
    this.sql.exec(
      'INSERT OR REPLACE INTO invites (from_id, from_name, from_avatar, code, server, at, expires) VALUES (?, ?, ?, ?, ?, ?, ?)',
      from.id,
      clean(from.name, MAX_NAME),
      from.avatar,
      normaliseCode(code),
      cleanUrl(server),
      now,
      now + INVITE_TTL_MS,
    );
    const delivered = this.online();
    this.push({
      type: 'invite',
      invite: {
        fromId: from.id,
        fromName: from.name,
        fromAvatarUrl: from.avatar,
        code: normaliseCode(code),
        server: cleanUrl(server),
        atMs: now,
        expiresMs: now + INVITE_TTL_MS,
      },
    });
    return json({ delivered });
  }

  // ---- chat -------------------------------------------------------------------------------

  private chat(friendId: string, me: MeRow): DurableObjectStub {
    return this.env.CHAT.get(this.env.CHAT.idFromName(dmChannel(me.user_id, friendId)));
  }

  private async sendMessage(me: MeRow, body: Record<string, any>): Promise<Response> {
    const friendId = String(body.friendId ?? '');
    if (!this.isFriend(friendId)) return fail('not_friends', 'You can only message friends', 403);
    const text = clean(body.text, MAX_MESSAGE);
    if (!text) return fail('empty_message', 'Message is empty', 400);

    const stored = await this.chat(friendId, me).fetch('https://do.invalid/append', {
      method: 'POST',
      body: JSON.stringify({ sender: me.user_id, name: me.name, text }),
    });
    if (!stored.ok) return stored;
    const message = ((await stored.json()) as { message: unknown }).message;
    // Delivery to the friend is best-effort: the message is already saved and will be in their history.
    await this.call(friendId, '/internal/message', { from: this.person(me), message });
    return json({ message });
  }

  private receiveMessage(from: Person, message: unknown): Response {
    if (!this.isFriend(from.id)) return fail('not_friends', 'Not friends', 403);
    this.sql.exec(
      'INSERT INTO unread (friend_id, n) VALUES (?, 1) ON CONFLICT(friend_id) DO UPDATE SET n = n + 1',
      from.id,
    );
    this.push({ type: 'message', friendId: from.id, message });
    return json({ ok: true });
  }

  private async history(me: MeRow, params: URLSearchParams): Promise<Response> {
    const friendId = params.get('friendId') ?? '';
    if (!this.isFriend(friendId)) return fail('not_friends', 'You can only read chats with friends', 403);
    const query = new URLSearchParams({ after: params.get('after') ?? '0', limit: params.get('limit') ?? '100' });
    return this.chat(friendId, me).fetch(`https://do.invalid/history?${query}`);
  }

  // ---- sockets and presence ---------------------------------------------------------------

  private openSocket(request: Request): Response {
    if (request.headers.get('Upgrade') !== 'websocket') return fail('upgrade_required', 'Expected a WebSocket', 426);
    if (this.activeSockets().length >= MAX_SOCKETS) return fail('too_many_devices', 'Too many open connections', 429);

    const wasOffline = !this.online();
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    this.ctx.acceptWebSocket(server);
    server.send(JSON.stringify({ type: 'hello', serverMs: Date.now() }));
    if (wasOffline) this.ctx.waitUntil(this.fanOut('/internal/presence', { id: this.me()!.user_id, online: true, at: Date.now() }));
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(socket: WebSocket, data: string | ArrayBuffer): Promise<void> {
    if (typeof data === 'string' && data.includes('"ping"')) {
      socket.send(JSON.stringify({ type: 'pong', serverMs: Date.now() }));
    }
  }

  async webSocketClose(socket: WebSocket): Promise<void> {
    this.socketGone(socket);
  }

  async webSocketError(socket: WebSocket): Promise<void> {
    this.socketGone(socket);
  }

  private socketGone(socket: WebSocket): void {
    try {
      socket.close(1000, 'closed');
    } catch {
      // Already closed.
    }
    const me = this.me();
    if (me && this.activeSockets(socket).length === 0) {
      this.ctx.waitUntil(this.fanOut('/internal/presence', { id: me.user_id, online: false, at: Date.now() }));
    }
  }

  private activeSockets(except?: WebSocket): WebSocket[] {
    return this.ctx.getWebSockets().filter((s) => s !== except && s.readyState === WebSocket.READY_STATE_OPEN);
  }

  private online(): boolean {
    return this.activeSockets().length > 0;
  }

  private push(event: unknown): void {
    const text = JSON.stringify(event);
    for (const socket of this.activeSockets()) {
      try {
        socket.send(text);
      } catch {
        // A dead socket is removed by its close handler.
      }
    }
  }

  // ---- helpers ----------------------------------------------------------------------------

  private call(id: string, path: string, body: unknown): Promise<Response> {
    return this.env.USER.get(this.env.USER.idFromName(id)).fetch(`https://do.invalid${path}`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  }

  /** Tell every friend, in parallel. Bounded by MAX_FRIENDS so it stays inside the subrequest budget. */
  private async fanOut(path: string, body: unknown): Promise<void> {
    const ids = this.sql.exec('SELECT id FROM friends').toArray().map((r) => String(r.id));
    await Promise.allSettled(ids.map((id) => this.call(id, path, body)));
  }

  private allow(key: string, limit: number, windowMs: number): boolean {
    const now = Date.now();
    const recent = (this.limits.get(key) ?? []).filter((t) => now - t < windowMs);
    if (recent.length >= limit) return false;
    recent.push(now);
    this.limits.set(key, recent);
    return true;
  }
}
