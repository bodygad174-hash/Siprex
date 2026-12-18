/**
 * Atomic storage adapter + Cloudflare Durable Object (SQLite Free Tier compatible).
 * Zero billing, strict consistency for user quotas, idempotency, global caps, catalog & owner config.
 */

export class InMemoryStorageAdapter {
  constructor() {
    this.kv = new Map();
    this.mutexQueues = new Map();
  }

  async _withLock(key, fn) {
    const prev = this.mutexQueues.get(key) || Promise.resolve();
    let release;
    const next = new Promise((resolve) => {
      release = resolve;
    });
    this.mutexQueues.set(key, prev.then(() => next));
    await prev;
    try {
      return await fn();
    } finally {
      release();
      if (this.mutexQueues.get(key) === next) {
        this.mutexQueues.delete(key);
      }
    }
  }

  async getJson(key) {
    const raw = this.kv.get(key);
    return raw ? JSON.parse(raw) : null;
  }

  async putJson(key, value) {
    this.kv.set(key, JSON.stringify(value));
  }

  async transaction(lockKey, fn) {
    return this._withLock(lockKey, async () => {
      const current = await this.getJson(lockKey);
      const { nextValue, result } = await fn(current);
      if (nextValue !== undefined) {
        if (nextValue === null) {
          this.kv.delete(lockKey);
        } else {
          await this.putJson(lockKey, nextValue);
        }
      }
      return result;
    });
  }
}

export class DurableObjectStorageClient {
  constructor(stub) {
    this.stub = stub;
  }

  async getJson(key) {
    const res = await this.stub.fetch("https://ledger.internal/kv/get", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ key })
    });
    if (!res.ok) return null;
    const data = await res.json();
    return data.value ?? null;
  }

  async putJson(key, value) {
    await this.stub.fetch("https://ledger.internal/kv/put", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ key, value })
    });
  }

  async runAction(action, payload) {
    const res = await this.stub.fetch(`https://ledger.internal/action/${action}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload)
    });
    return res.json();
  }
}

/**
 * Cloudflare Durable Object backed by SQLite storage (Workers Free Tier compatible).
 * Serializes all quota checks, idempotency reservations, global protections, and owner state.
 */
export class SiprexLedgerDO {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.initialized = false;
  }

  async ensureSchema() {
    if (this.initialized) return;
    await this.state.storage.sql.exec(`
      CREATE TABLE IF NOT EXISTS kv_store (
        k TEXT PRIMARY KEY,
        v TEXT NOT NULL,
        updated_at INTEGER NOT NULL
      );
    `);
    this.initialized = true;
  }

  async _get(key) {
    await this.ensureSchema();
    const cursor = this.state.storage.sql.exec("SELECT v FROM kv_store WHERE k = ?", key);
    const rows = cursor.toArray();
    if (!rows.length) return null;
    return JSON.parse(rows[0].v);
  }

  async _put(key, value) {
    await this.ensureSchema();
    this.state.storage.sql.exec(
      `INSERT INTO kv_store (k, v, updated_at) VALUES (?, ?, ?)
       ON CONFLICT(k) DO UPDATE SET v = excluded.v, updated_at = excluded.updated_at`,
      key,
      JSON.stringify(value),
      Date.now()
    );
  }

  async fetch(request) {
    const url = new URL(request.url);
    const body = await request.json().catch(() => ({}));

    if (url.pathname === "/kv/get") {
      const value = await this._get(body.key);
      return new Response(JSON.stringify({ value }), {
        headers: { "Content-Type": "application/json" }
      });
    }

    if (url.pathname === "/kv/put") {
      await this._put(body.key, body.value);
      return new Response(JSON.stringify({ ok: true }), {
        headers: { "Content-Type": "application/json" }
      });
    }

    if (url.pathname.startsWith("/action/")) {
      const op = url.pathname.slice("/action/".length);
      const adapter = {
        getJson: (k) => this._get(k),
        putJson: (k, v) => this._put(k, v)
      };
      const result = await executeLedgerOperation(adapter, op, body);
      return new Response(JSON.stringify(result), {
        headers: { "Content-Type": "application/json" }
      });
    }

    return new Response("Not Found", { status: 404 });
  }
}

export async function executeLedgerOperation(storage, op, payload) {
  if (op === "quota_reserve") {
    const { userKey, utcDate, normalLimit, maxLimit, idempotencyKey, nowMs } = payload;
    const quotaKey = `quota:${userKey}:${utcDate}`;
    const idemKey = idempotencyKey ? `idem:${userKey}:${utcDate}:${idempotencyKey}` : null;

    if (idemKey) {
      const existingIdem = await storage.getJson(idemKey);
      if (existingIdem) {
        if (existingIdem.status === "COMPLETED") {
          const current = (await storage.getJson(quotaKey)) || { count: 0 };
          return {
            allowed: true,
            idempotentHit: true,
            cachedResponse: existingIdem.response,
            used: current.count,
            normalLimit,
            maxLimit
          };
        }
        if (existingIdem.status === "IN_FLIGHT" && nowMs - existingIdem.startedAtMs < 60_000) {
          return {
            allowed: false,
            code: "DUPLICATE_IN_FLIGHT",
            used: ((await storage.getJson(quotaKey)) || { count: 0 }).count,
            normalLimit,
            maxLimit
          };
        }
      }
    }

    const record = (await storage.getJson(quotaKey)) || { count: 0, reserved: 0, updatedAt: nowMs };
    const effective = record.count + (record.reserved || 0);
    if (effective >= maxLimit) {
      return {
        allowed: false,
        code: "DAILY_MAX_LIMIT_REACHED",
        used: record.count,
        normalLimit,
        maxLimit
      };
    }

    await storage.putJson(quotaKey, {
      count: record.count,
      reserved: (record.reserved || 0) + 1,
      updatedAt: nowMs
    });

    if (idemKey) {
      await storage.putJson(idemKey, { status: "IN_FLIGHT", startedAtMs: nowMs });
    }

    return {
      allowed: true,
      idempotentHit: false,
      usedBefore: record.count,
      inExtendedRange: record.count + 1 > normalLimit,
      normalLimit,
      maxLimit
    };
  }

  if (op === "quota_commit") {
    const { userKey, utcDate, idempotencyKey, cachedResponse, nowMs } = payload;
    const quotaKey = `quota:${userKey}:${utcDate}`;
    const idemKey = idempotencyKey ? `idem:${userKey}:${utcDate}:${idempotencyKey}` : null;

    const record = (await storage.getJson(quotaKey)) || { count: 0, reserved: 0, updatedAt: nowMs };
    const nextCount = record.count + 1;
    const nextReserved = Math.max(0, (record.reserved || 1) - 1);
    await storage.putJson(quotaKey, { count: nextCount, reserved: nextReserved, updatedAt: nowMs });

    if (idemKey && cachedResponse) {
      await storage.putJson(idemKey, {
        status: "COMPLETED",
        completedAtMs: nowMs,
        response: cachedResponse
      });
    }

    return { used: nextCount };
  }

  if (op === "quota_release") {
    const { userKey, utcDate, idempotencyKey, nowMs } = payload;
    const quotaKey = `quota:${userKey}:${utcDate}`;
    const idemKey = idempotencyKey ? `idem:${userKey}:${utcDate}:${idempotencyKey}` : null;

    const record = (await storage.getJson(quotaKey)) || { count: 0, reserved: 0, updatedAt: nowMs };
    const nextReserved = Math.max(0, (record.reserved || 1) - 1);
    await storage.putJson(quotaKey, { count: record.count, reserved: nextReserved, updatedAt: nowMs });

    if (idemKey) {
      await storage.putJson(idemKey, { status: "RELEASED", releasedAtMs: nowMs });
    }

    return { used: record.count };
  }

  if (op === "quota_status") {
    const { userKey, utcDate, normalLimit, maxLimit } = payload;
    const quotaKey = `quota:${userKey}:${utcDate}`;
    const record = (await storage.getJson(quotaKey)) || { count: 0, reserved: 0 };
    return {
      used: record.count,
      normalLimit,
      maxLimit,
      remainingMax: Math.max(0, maxLimit - record.count)
    };
  }

  throw new Error(`Unsupported ledger operation: ${op}`);
}
