import { getUtcDateString } from "./quotaManager.mjs";
import { redactSecrets } from "./zeroCostPolicy.mjs";

const GLOBAL_STATS_KEY = "global:stats:v1";
const PROVIDER_HEALTH_KEY = "global:provider_health:v1";
const ERROR_LOG_KEY = "global:error_log:v1";

export class GlobalQuotaProtector {
  constructor({ config, storage, nowFn = () => Date.now() }) {
    this.config = config;
    this.storage = storage;
    this.nowFn = nowFn;
    this.inFlightByProvider = new Map();
    this.clientWindowMap = new Map();
  }

  checkClientRateLimit(clientKey) {
    const now = this.nowFn();
    const windowMs = 60_000;
    const prev = this.clientWindowMap.get(clientKey) || [];
    const active = prev.filter((ts) => now - ts < windowMs);
    if (active.length >= this.config.rateLimitMaxRequestsPerMinute) {
      const oldest = active[0] || now;
      const retryAfterSeconds = Math.max(1, Math.ceil((oldest + windowMs - now) / 1000));
      return { allowed: false, retryAfterSeconds };
    }
    active.push(now);
    this.clientWindowMap.set(clientKey, active);
    return { allowed: true };
  }

  async canCallProvider(providerId) {
    const now = this.nowFn();
    const utcDate = getUtcDateString(now);

    const stats = (await this.storage.getJson(GLOBAL_STATS_KEY)) || {};
    const dayStats = stats[utcDate] || { totalRequests: 0 };
    if (dayStats.totalRequests >= this.config.globalDailyRequestCap) {
      return {
        allowed: false,
        reasonCode: "GLOBAL_DAILY_FREE_BUDGET_EXHAUSTED",
        retryAfterSeconds: 300
      };
    }

    const healthMap = (await this.storage.getJson(PROVIDER_HEALTH_KEY)) || {};
    const pHealth = healthMap[providerId];
    if (pHealth && pHealth.suspendedUntilMs && now < pHealth.suspendedUntilMs) {
      return {
        allowed: false,
        reasonCode: pHealth.reasonCode || "PROVIDER_TEMPORARILY_SUSPENDED",
        retryAfterSeconds: Math.max(1, Math.ceil((pHealth.suspendedUntilMs - now) / 1000))
      };
    }

    const active = this.inFlightByProvider.get(providerId) || 0;
    if (active >= this.config.perProviderConcurrencyCap) {
      return {
        allowed: false,
        reasonCode: "PROVIDER_CONCURRENCY_LIMIT",
        retryAfterSeconds: 5
      };
    }

    return { allowed: true };
  }

  acquireProviderSlot(providerId) {
    const active = this.inFlightByProvider.get(providerId) || 0;
    this.inFlightByProvider.set(providerId, active + 1);
  }

  releaseProviderSlot(providerId) {
    const active = this.inFlightByProvider.get(providerId) || 0;
    this.inFlightByProvider.set(providerId, Math.max(0, active - 1));
  }

  async recordProviderSuccess(providerId, modelId, totalTokens = 0) {
    const now = this.nowFn();
    const utcDate = getUtcDateString(now);

    const healthMap = (await this.storage.getJson(PROVIDER_HEALTH_KEY)) || {};
    healthMap[providerId] = {
      status: "HEALTHY",
      consecutiveFailures: 0,
      suspendedUntilMs: 0,
      lastSuccessAtIso: new Date(now).toISOString(),
      lastModelId: modelId
    };
    await this.storage.putJson(PROVIDER_HEALTH_KEY, healthMap);

    const stats = (await this.storage.getJson(GLOBAL_STATS_KEY)) || {};
    const day = stats[utcDate] || { totalRequests: 0, totalSuccesses: 0, totalTokens: 0, byProvider: {} };
    day.totalRequests += 1;
    day.totalSuccesses += 1;
    day.totalTokens += totalTokens;
    day.byProvider[providerId] = (day.byProvider[providerId] || 0) + 1;
    stats[utcDate] = day;
    await this.storage.putJson(GLOBAL_STATS_KEY, stats);
  }

  async recordProviderFailure(providerId, { statusCode, errorCode, message, retryAfterSeconds }) {
    const now = this.nowFn();
    const healthMap = (await this.storage.getJson(PROVIDER_HEALTH_KEY)) || {};
    const prev = healthMap[providerId] || { consecutiveFailures: 0 };
    const failures = prev.consecutiveFailures + 1;

    let backoffSeconds = 0;
    if (statusCode === 429) {
      backoffSeconds = retryAfterSeconds || Math.min(900, 30 * Math.pow(2, Math.min(4, failures - 1)));
    } else if (statusCode === 402 || statusCode === 401 || statusCode === 403) {
      backoffSeconds = 600;
    } else if (statusCode >= 500 || statusCode === 504) {
      backoffSeconds = Math.min(180, 15 * failures);
    }

    healthMap[providerId] = {
      status: backoffSeconds > 0 ? "SUSPENDED" : "DEGRADED",
      consecutiveFailures: failures,
      suspendedUntilMs: backoffSeconds > 0 ? now + backoffSeconds * 1000 : 0,
      reasonCode: errorCode,
      lastFailureAtIso: new Date(now).toISOString()
    };
    await this.storage.putJson(PROVIDER_HEALTH_KEY, healthMap);

    const logs = (await this.storage.getJson(ERROR_LOG_KEY)) || [];
    logs.unshift({
      atIso: new Date(now).toISOString(),
      providerId,
      statusCode,
      errorCode,
      message: redactSecrets(message).slice(0, 180)
    });
    await this.storage.putJson(ERROR_LOG_KEY, logs.slice(0, 30));
  }

  async getAggregateSnapshot() {
    const now = this.nowFn();
    const utcDate = getUtcDateString(now);
    const stats = (await this.storage.getJson(GLOBAL_STATS_KEY)) || {};
    const day = stats[utcDate] || { totalRequests: 0, totalSuccesses: 0, totalTokens: 0, byProvider: {} };
    const healthMap = (await this.storage.getJson(PROVIDER_HEALTH_KEY)) || {};
    const recentErrors = (await this.storage.getJson(ERROR_LOG_KEY)) || [];
    return {
      utcDate,
      globalDailyRequestCap: this.config.globalDailyRequestCap,
      globalRequestsToday: day.totalRequests,
      globalSuccessesToday: day.totalSuccesses,
      globalTokensToday: day.totalTokens,
      requestsByProvider: day.byProvider,
      providerHealth: healthMap,
      recentErrors
    };
  }
}
