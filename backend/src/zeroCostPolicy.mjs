export const ZERO_COST_POLICY = Object.freeze({
  FREE_ONLY: true,
  PAID_FALLBACK_ALLOWED: false,
  BILLING_ENABLED: false,
  NORMAL_DAILY_QUESTIONS_PER_USER: 20,
  MAX_DAILY_QUESTIONS_PER_USER: 50,
  GLOBAL_DAILY_REQUEST_CAP: 25000,
  PER_PROVIDER_CONCURRENCY_CAP: 6
});

export const CAPABILITY_CATEGORIES = Object.freeze([
  "CODING",
  "GENERAL_CHAT",
  "REASONING",
  "MATHEMATICS",
  "IMAGE_UNDERSTANDING",
  "DOCUMENT_LONG_CONTEXT",
  "MULTILINGUAL",
  "TOOL_CALLING",
  "STRUCTURED_OUTPUT",
  "SHORT_ANSWERS",
  "LONG_EXPLANATIONS",
  "CODE_DEBUGGING",
  "CODE_GENERATION"
]);

export const REASON_CODES = Object.freeze({
  MODEL_PRICE_UNVERIFIED: "MODEL_PRICE_UNVERIFIED",
  PAID_MODEL_BLOCKED: "PAID_MODEL_BLOCKED",
  MODEL_UNAVAILABLE: "MODEL_UNAVAILABLE",
  NO_ELIGIBLE_FREE_MODEL: "NO_ELIGIBLE_FREE_MODEL",
  MODALITY_UNSUPPORTED: "MODALITY_UNSUPPORTED",
  PAID_FALLBACK_BLOCKED: "PAID_FALLBACK_BLOCKED",
  BILLING_DISABLED_BY_POLICY: "BILLING_DISABLED_BY_POLICY"
});

export function redactSecrets(text) {
  return String(text || "")
    .replace(/sk-or-[a-zA-Z0-9_-]+/g, "[REDACTED]")
    .replace(/AIza[0-9A-Za-z_-]{20,}/g, "[REDACTED]")
    .replace(/Bearer\s+[a-zA-Z0-9._-]+/gi, "Bearer [REDACTED]");
}

function parseStrictFalseFlag(val, expected) {
  if (val === undefined || val === null || val === "") return expected;
  if (typeof val === "boolean") return val;
  const s = String(val).trim().toLowerCase();
  if (s === "true") return true;
  if (s === "false") return false;
  return expected;
}

export function loadWorkerConfig(env = {}) {
  const freeOnlyInput = parseStrictFalseFlag(env.FREE_ONLY, true);
  const paidFallbackInput = parseStrictFalseFlag(env.PAID_FALLBACK_ALLOWED, false);
  const billingEnabledInput = parseStrictFalseFlag(env.BILLING_ENABLED, false);

  const policyViolation = !freeOnlyInput || paidFallbackInput || billingEnabledInput;

  const normalDailyLimit = Math.min(
    ZERO_COST_POLICY.NORMAL_DAILY_QUESTIONS_PER_USER,
    Math.max(1, Number.parseInt(env.NORMAL_DAILY_QUESTIONS_PER_USER || "20", 10) || 20)
  );
  const maxDailyLimit = Math.min(
    ZERO_COST_POLICY.MAX_DAILY_QUESTIONS_PER_USER,
    Math.max(normalDailyLimit, Number.parseInt(env.MAX_DAILY_QUESTIONS_PER_USER || "50", 10) || 50)
  );

  return {
    freeOnly: true,
    paidFallbackAllowed: false,
    billingEnabled: false,
    policyViolation,
    policyViolationMessage: policyViolation
      ? "Zero-cost policy violation attempted in environment config; paid features remain forcibly disabled."
      : null,
    normalDailyQuestionsPerUser: normalDailyLimit,
    maxDailyQuestionsPerUser: maxDailyLimit,
    globalDailyRequestCap: Math.max(
      1,
      Number.parseInt(env.GLOBAL_DAILY_REQUEST_CAP || String(ZERO_COST_POLICY.GLOBAL_DAILY_REQUEST_CAP), 10) ||
        ZERO_COST_POLICY.GLOBAL_DAILY_REQUEST_CAP
    ),
    perProviderConcurrencyCap: Math.max(
      1,
      Math.min(20, Number.parseInt(env.PER_PROVIDER_CONCURRENCY_CAP || "6", 10) || 6)
    ),
    openRouterApiKey: String(env.OPENROUTER_API_KEY || "").trim(),
    geminiApiKey: String(env.GEMINI_API_KEY || "").trim(),
    futureProviderApiKey: String(env.FUTURE_FREE_PROVIDER_API_KEY || "").trim(),
    futureProviderBaseUrl: String(env.FUTURE_FREE_PROVIDER_BASE_URL || "").trim(),
    futureProviderModelId: String(env.FUTURE_FREE_PROVIDER_MODEL_ID || "").trim(),
    sessionSigningSecret: String(env.SIPREX_SESSION_SIGNING_SECRET || env.SIPREX_PROXY_AUTH_TOKEN || "").trim(),
    ownerAdminToken: String(env.OWNER_ADMIN_TOKEN || "").trim(),
    firebaseProjectId: String(env.FIREBASE_PROJECT_ID || "").trim(),
    proxyAuthToken: String(env.SIPREX_PROXY_AUTH_TOKEN || "").trim(),
    allowUnauthenticatedDev: String(env.ALLOW_UNAUTHENTICATED_DEV || "").trim() === "true",
    rateLimitMaxRequestsPerMinute: Math.max(
      2,
      Number.parseInt(env.RATE_LIMIT_MAX_REQUESTS || "25", 10) || 25
    ),
    catalogTtlMs: Math.max(60_000, Number.parseInt(env.CATALOG_TTL_MS || "900000", 10) || 900_000),
    maxTokensCap: Math.min(4096, Math.max(64, Number.parseInt(env.MAX_TOKENS_CAP || "2048", 10) || 2048)),
    maxBodyBytes: Math.max(16_384, Number.parseInt(env.MAX_BODY_BYTES || "2097152", 10) || 2_097_152),
    port: Number.parseInt(env.PORT || "8080", 10) || 8080,
    openRouterBaseUrl: String(env.OPENROUTER_BASE_URL || "https://openrouter.ai/api/v1").replace(/\/+$/, ""),
    geminiBaseUrl: String(env.GEMINI_BASE_URL || "https://generativelanguage.googleapis.com/v1beta").replace(/\/+$/, "")
  };
}
