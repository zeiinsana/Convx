/**
 * One global object that maps friend codes to user ids, and throttles sign-ups per IP.
 * Everything else is sharded per user, so this is the only place two users meet.
 */

import { DurableObject } from 'cloudflare:workers';
import type { Env } from './index';
import { fail, json } from './util';

const REGISTER_LIMIT = 10;
const REGISTER_WINDOW_MS = 60 * 60 * 1000;

export class DirectoryDO extends DurableObject<Env> {
  private readonly sql: SqlStorage;
  /** Throttle counters are deliberately in memory: losing them on eviction only forgives, never locks out. */
  private readonly registrations = new Map<string, number[]>();

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec('CREATE TABLE IF NOT EXISTS codes (code TEXT PRIMARY KEY, user_id TEXT NOT NULL)');
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const body = request.method === 'POST' ? ((await request.json().catch(() => ({}))) as Record<string, string>) : {};

    if (url.pathname === '/throttle') {
      const now = Date.now();
      const key = body.ip ?? 'unknown';
      const recent = (this.registrations.get(key) ?? []).filter((t) => now - t < REGISTER_WINDOW_MS);
      if (recent.length >= REGISTER_LIMIT) return fail('rate_limited', 'Too many sign-ups from this network', 429);
      recent.push(now);
      this.registrations.set(key, recent);
      return json({ ok: true });
    }

    if (url.pathname === '/claim') {
      const taken = this.sql.exec('SELECT 1 FROM codes WHERE code = ?', body.code).toArray().length > 0;
      if (taken) return fail('code_taken', 'Friend code already in use', 409);
      this.sql.exec('INSERT INTO codes (code, user_id) VALUES (?, ?)', body.code, body.userId);
      return json({ ok: true });
    }

    if (url.pathname === '/release') {
      this.sql.exec('DELETE FROM codes WHERE code = ?', body.code);
      return json({ ok: true });
    }

    if (url.pathname === '/lookup') {
      const row = this.sql.exec('SELECT user_id FROM codes WHERE code = ?', body.code).toArray()[0];
      return row ? json({ userId: row.user_id }) : fail('not_found', 'No one has that friend code', 404);
    }

    return fail('not_found', 'Unknown route', 404);
  }
}
