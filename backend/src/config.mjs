export const OPENROUTER_CHAT_URL = "https://openrouter.ai/api/v1/chat/completions";
export const OPENROUTER_KEY_INFO_URL = "https://openrouter.ai/api/v1/key";

export const ALLOWED_MODELS = new Set([
  "google/gemini-4-hydrogen",
  "openai/gpt-6.3-astra"
]);

export function loadConfig(env = process.env) {
  return {
    openRouterApiKey: (env.OPENROUTER_API_KEY || "").trim(),
    firebaseProjectId: (env.FIREBASE_PROJECT_ID || "").trim(),
    proxyAuthToken: (env.SIPREX_PROXY_AUTH_TOKEN || "").trim(),
    allowUnauthenticatedDev: env.ALLOW_UNAUTHENTICATED_DEV === "true",
    rateLimitMaxRequests: Math.max(1, Number.parseInt(env.RATE_LIMIT_MAX_REQUESTS || "30", 10) || 30),
    rateLimitWindowMs: Math.max(1000, Number.parseInt(env.RATE_LIMIT_WINDOW_MS || "60000", 10) || 60000),
    maxDailyEstimatedCostUsd: Math.max(0.05, Number.parseFloat(env.MAX_DAILY_ESTIMATED_COST_USD || "2.5") || 2.5),
    maxTokensCap: Math.min(4096, Math.max(64, Number.parseInt(env.MAX_TOKENS_CAP || "2048", 10) || 2048)),
    maxBodyBytes: Math.max(16_384, Number.parseInt(env.MAX_BODY_BYTES || "2097152", 10) || 2_097_152),
    port: Number.parseInt(env.PORT || "8080", 10) || 8080
  };
}
