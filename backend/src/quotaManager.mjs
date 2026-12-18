import { executeLedgerOperation } from "./storageAdapter.mjs";

export function getUtcDateString(nowMs = Date.now()) {
  return new Date(nowMs).toISOString().slice(0, 10);
}

export function getNextUtcMidnightIso(nowMs = Date.now()) {
  const d = new Date(nowMs);
  const next = Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate() + 1, 0, 0, 0, 0);
  return new Date(next).toISOString();
}

export function buildQuotaSnapshot({ used, normalLimit, maxLimit, nowMs }) {
  const clampedUsed = Math.max(0, used);
  const remainingMax = Math.max(0, maxLimit - clampedUsed);
  const remainingNormal = Math.max(0, normalLimit - clampedUsed);
  const softWarning = clampedUsed >= normalLimit && clampedUsed < maxLimit;
  const hardBlocked = clampedUsed >= maxLimit;

  return {
    usedToday: clampedUsed,
    normalAllowance: normalLimit,
    maxAllowance: maxLimit,
    remainingNormalAllowance: remainingNormal,
    remainingMaxAllowance: remainingMax,
    softWarningActive: softWarning,
    hardBlocked,
    resetsAtUtcIso: getNextUtcMidnightIso(nowMs),
    warningMessage: hardBlocked
      ? `Daily maximum cloud allowance (${clampedUsed} / ${maxLimit}) reached. Use Offline AI or wait until reset.`
      : softWarning
        ? `Normal daily allowance (${normalLimit}) reached; using extended buffer (${clampedUsed} / ${maxLimit}).`
        : null
  };
}

export class QuotaManager {
  constructor({ config, storage, ledgerClient = null, nowFn = () => Date.now() }) {
    this.config = config;
    this.storage = storage;
    this.ledgerClient = ledgerClient;
    this.nowFn = nowFn;
  }

  async _runLedger(op, payload) {
    if (this.ledgerClient) {
      return this.ledgerClient.runAction(op, payload);
    }
    return this.storage.transaction(`ledger:${payload.userKey}:${payload.utcDate}`, async () => {
      const result = await executeLedgerOperation(this.storage, op, payload);
      return { nextValue: undefined, result };
    });
  }

  async getQuotaStatus(userKey) {
    const nowMs = this.nowFn();
    const utcDate = getUtcDateString(nowMs);
    const res = await this._runLedger("quota_status", {
      userKey,
      utcDate,
      normalLimit: this.config.normalDailyQuestionsPerUser,
      maxLimit: this.config.maxDailyQuestionsPerUser,
      nowMs
    });
    return buildQuotaSnapshot({
      used: res.used,
      normalLimit: res.normalLimit,
      maxLimit: res.maxLimit,
      nowMs
    });
  }

  async reserveQuota(userKey, idempotencyKey = null) {
    const nowMs = this.nowFn();
    const utcDate = getUtcDateString(nowMs);
    const res = await this._runLedger("quota_reserve", {
      userKey,
      utcDate,
      normalLimit: this.config.normalDailyQuestionsPerUser,
      maxLimit: this.config.maxDailyQuestionsPerUser,
      idempotencyKey,
      nowMs
    });
    return {
      ...res,
      utcDate,
      snapshot: buildQuotaSnapshot({
        used: res.idempotentHit ? res.used : res.allowed ? res.usedBefore : res.used,
        normalLimit: this.config.normalDailyQuestionsPerUser,
        maxLimit: this.config.maxDailyQuestionsPerUser,
        nowMs
      })
    };
  }

  async commitQuota(userKey, utcDate, idempotencyKey = null, cachedResponse = null) {
    const nowMs = this.nowFn();
    const res = await this._runLedger("quota_commit", {
      userKey,
      utcDate,
      idempotencyKey,
      cachedResponse,
      nowMs
    });
    return buildQuotaSnapshot({
      used: res.used,
      normalLimit: this.config.normalDailyQuestionsPerUser,
      maxLimit: this.config.maxDailyQuestionsPerUser,
      nowMs
    });
  }

  async releaseQuota(userKey, utcDate, idempotencyKey = null) {
    const nowMs = this.nowFn();
    const res = await this._runLedger("quota_release", {
      userKey,
      utcDate,
      idempotencyKey,
      nowMs
    });
    return buildQuotaSnapshot({
      used: res.used,
      normalLimit: this.config.normalDailyQuestionsPerUser,
      maxLimit: this.config.maxDailyQuestionsPerUser,
      nowMs
    });
  }
}
