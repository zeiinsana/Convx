/**
 * One object per chat channel: `dm:<idA>:<idB>` for two friends, `party:<CODE>` for a party.
 *
 * It stores the recent history and, for channels with live listeners, fans new messages out over
 * hibernating WebSockets. Direct messages are delivered to people through their UserDO, so this
 * object only holds sockets for party channels.
 */

import { DurableObject } from 'cloudflare:workers';
import type { Env } from './index';
import { HISTORY_LIMIT, MAX_MESSAGE, clean, fail, json } from './util';

const MAX_SOCKETS = 30;
const RATE_LIMIT = 20;
const RATE_WINDOW_MS = 10_000;

interface StoredMessage {
  id: number;
  sender: string;
  name: string;
  text: string;
  at: number;
}

interface SocketIdentity {
  id: string;
  name: string;
}

export class ChatDO extends DurableObject<Env> {
  private readonly sql: SqlStorage;
  private readonly recent = new Map<string, number[]>();

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec(
      'CREATE TABLE IF NOT EXISTS messages (id INTEGER PRIMARY KEY AUTOINCREMENT, sender TEXT NOT NULL, name TEXT NOT NULL, text TEXT NOT NULL, at INTEGER NOT NULL)',
    );
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);

    if (url.pathname === '/ws') return this.openSocket(request);

    if (url.pathname === '/append' && request.method === 'POST') {
      const body = (await request.json().catch(() => ({}))) as {
        sender?: string;
        name?: string;
        text?: string;
        expireMs?: number;
      };
      const result = await this.append(body.sender ?? '', body.name ?? '', body.text ?? '', body.expireMs);
      return 'error' in result ? fail(result.error, result.message, result.status) : json({ message: result });
    }

    if (url.pathname === '/history') {
      const after = Number(url.searchParams.get('after') ?? 0) || 0;
      const limit = Math.min(Number(url.searchParams.get('limit') ?? 100) || 100, HISTORY_LIMIT);
      // Oldest-first for the client, but selected newest-first so `limit` keeps the most recent ones.
      const rows = this.sql
        .exec('SELECT id, sender, name, text, at FROM messages WHERE id > ? ORDER BY id DESC LIMIT ?', after, limit)
        .toArray()
        .reverse();
      return json({ messages: rows });
    }

    if (url.pathname === '/clear') {
      this.sql.exec('DELETE FROM messages');
      return json({ ok: true });
    }

    return fail('not_found', 'Unknown route', 404);
  }

  private async append(
    sender: string,
    name: string,
    rawText: string,
    expireMs?: number,
  ): Promise<StoredMessage | { error: string; message: string; status: number }> {
    const text = clean(rawText, MAX_MESSAGE);
    if (!sender || !text) return { error: 'empty_message', message: 'Message is empty', status: 400 };

    const now = Date.now();
    const recent = (this.recent.get(sender) ?? []).filter((t) => now - t < RATE_WINDOW_MS);
    if (recent.length >= RATE_LIMIT) {
      return { error: 'rate_limited', message: 'You are sending messages too fast', status: 429 };
    }
    recent.push(now);
    this.recent.set(sender, recent);

    const safeName = clean(name, 40) || 'Someone';
    const id = this.sql
      .exec('INSERT INTO messages (sender, name, text, at) VALUES (?, ?, ?, ?) RETURNING id', sender, safeName, text, now)
      .one().id as number;
    this.sql.exec('DELETE FROM messages WHERE id <= ?', id - HISTORY_LIMIT);

    const message: StoredMessage = { id, sender, name: safeName, text, at: now };
    for (const socket of this.ctx.getWebSockets()) {
      try {
        socket.send(JSON.stringify({ type: 'message', message }));
      } catch {
        // A socket that cannot be written to is already closing; its close handler cleans up.
      }
    }
    if (expireMs) await this.ctx.storage.setAlarm(now + expireMs);
    return message;
  }

  private openSocket(request: Request): Response {
    if (request.headers.get('Upgrade') !== 'websocket') return fail('upgrade_required', 'Expected a WebSocket', 426);
    if (this.ctx.getWebSockets().length >= MAX_SOCKETS) return fail('room_full', 'This chat is full', 429);

    const identity: SocketIdentity = {
      id: request.headers.get('x-user-id') ?? '',
      name: request.headers.get('x-user-name') ?? 'Someone',
    };
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    this.ctx.acceptWebSocket(server);
    server.serializeAttachment(identity);
    server.send(JSON.stringify({ type: 'hello', serverMs: Date.now() }));
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(socket: WebSocket, data: string | ArrayBuffer): Promise<void> {
    if (typeof data !== 'string') return;
    let frame: { type?: string; text?: string };
    try {
      frame = JSON.parse(data);
    } catch {
      return;
    }
    if (frame.type === 'ping') {
      socket.send(JSON.stringify({ type: 'pong', serverMs: Date.now() }));
      return;
    }
    if (frame.type === 'send') {
      const who = socket.deserializeAttachment() as SocketIdentity | null;
      if (!who) return;
      const result = await this.append(who.id, who.name, frame.text ?? '', 24 * 60 * 60 * 1000);
      if ('error' in result) socket.send(JSON.stringify({ type: 'error', error: result.error, message: result.message }));
    }
  }

  async webSocketClose(socket: WebSocket, code: number): Promise<void> {
    try {
      socket.close(code, 'closed');
    } catch {
      // Already closed.
    }
  }

  /** Party chat is disposable: a day after the last message the history is wiped. */
  async alarm(): Promise<void> {
    this.sql.exec('DELETE FROM messages');
  }
}
