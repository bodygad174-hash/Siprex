export class SlidingWindowLimiter {
  constructor({ maxRequests = 30, windowMs = 60_000, maxDailyCostUsd = 2.5, nowFn = () => Date.now() } = {}) {
    this.maxRequests = maxRequests;
    this.windowMs = windowMs;
    this.maxDailyCostUsd = maxDailyCostUsd;
    this.nowFn = nowFn;
    this.clients = new Map();
    this.dailyCostDayKey = "";
    this.dailyCostUsd = 0;
  }

  _dayKey(now) {
    return new Date(now).toISOString().slice(0, 10);
  }

  _rolloverDayIfNeeded(now) {
    const key = this._dayKey(now);
    if (key !== this.dailyCostDayKey) {
      this.dailyCostDayKey = key;
      this.dailyCostUsd = 0;
    }
  }

  checkAndConsume(clientKey) {
    const now = this.nowFn();
    this._rolloverDayIfNeeded(now);

    if (this.dailyCostUsd >= this.maxDailyCostUsd) {
      return {
        allowed: false,
        statusCode: 402,
        code: "DAILY_BUDGET_CAP_REACHED",
        retryAfterSeconds: 3600
      };
    }

    const key = clientKey || "anonymous";
    const cutoff = now - this.windowMs;
    const timestamps = (this.clients.get(key) || []).filter((ts) => ts > cutoff);

    if (timestamps.length >= this.maxRequests) {
      const oldest = timestamps[0];
      const retryAfterMs = Math.max(1000, oldest + this.windowMs - now);
      this.clients.set(key, timestamps);
      return {
        allowed: false,
        statusCode: 429,
        code: "RATE_LIMIT_EXCEEDED",
        retryAfterSeconds: Math.ceil(retryAfterMs / 1000)
      };
    }

    timestamps.push(now);
    this.clients.set(key, timestamps);

    // Opportunistic prune to keep memory bounded
    if (this.clients.size > 2000) {
      for (const [k, list] of this.clients.entries()) {
        if (list.every((ts) => ts <= cutoff)) {
          this.clients.delete(k);
        }
      }
    }

    return { allowed: true, remaining: Math.max(0, this.maxRequests - timestamps.length) };
  }

  recordUsageCost(costUsd) {
    const now = this.nowFn();
    this._rolloverDayIfNeeded(now);
    if (Number.isFinite(costUsd) && costUsd > 0) {
      this.dailyCostUsd += costUsd;
    }
  }
}
