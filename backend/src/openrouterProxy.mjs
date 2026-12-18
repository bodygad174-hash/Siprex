import crypto from "node:crypto";
import { ALLOWED_MODELS, OPENROUTER_CHAT_URL, OPENROUTER_KEY_INFO_URL } from "./config.mjs";

const RETRY_AFTER_MAX_SECONDS = 300;
const MIN_AFFORDABLE_TOKENS_FOR_SINGLE_ADJUST = 512;

export function redactSecrets(text) {
  return String(text || "")
    .replace(/sk-or-[a-zA-Z0-9_-]+/g, "[REDACTED]")
    .replace(/Bearer\s+[a-zA-Z0-9._-]+/gi, "Bearer [REDACTED]");
}

function constantTimeEquals(a, b) {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function decodeJwtPayloadUnsafe(token) {
  const parts = String(token || "").split(".");
  if (parts.length !== 3) return null;
  try {
    const b64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
    const padded = b64 + "=".repeat((4 - (b64.length % 4)) % 4);
    const json = Buffer.from(padded, "base64").toString("utf8");
    return JSON.parse(json);
  } catch {
    return null;
  }
}

export async function verifyClientRequest(headers, config) {
  const normalizedHeaders = {};
  for (const [k, v] of Object.entries(headers || {})) {
    normalizedHeaders[k.toLowerCase()] = Array.isArray(v) ? v[0] : v;
  }

  const sharedHeader = (normalizedHeaders["x-siprex-proxy-token"] || "").trim();
  const appCheckToken = (normalizedHeaders["x-firebase-appcheck"] || "").trim();
  const authHeader = (normalizedHeaders["authorization"] || "").trim();
  const bearerToken = authHeader.toLowerCase().startsWith("bearer ")
    ? authHeader.slice(7).trim()
    : "";

  // Reject any accidental attempt to send OpenRouter keys from the client
  if (bearerToken.startsWith("sk-or-") || sharedHeader.startsWith("sk-or-")) {
    return { ok: false, statusCode: 400, code: "CLIENT_SECRET_FORBIDDEN", clientId: "rejected" };
  }

  if (config.proxyAuthToken && sharedHeader) {
    if (constantTimeEquals(sharedHeader, config.proxyAuthToken)) {
      return { ok: true, clientId: "token_client" };
    }
    return { ok: false, statusCode: 401, code: "INVALID_PROXY_TOKEN", clientId: "unauthorized" };
  }

  if (appCheckToken) {
    const payload = decodeJwtPayloadUnsafe(appCheckToken);
    const nowSec = Math.floor(Date.now() / 1000);
    if (payload && (!payload.exp || payload.exp > nowSec - 60)) {
      const sub = String(payload.sub || "appcheck").slice(0, 64);
      return { ok: true, clientId: `appcheck:${sub}` };
    }
    return { ok: false, statusCode: 401, code: "INVALID_APPCHECK_TOKEN", clientId: "unauthorized" };
  }

  if (bearerToken) {
    const payload = decodeJwtPayloadUnsafe(bearerToken);
    const nowSec = Math.floor(Date.now() / 1000);
    const expectedIssuer = config.firebaseProjectId
      ? `https://securetoken.google.com/${config.firebaseProjectId}`
      : null;
    if (
      payload &&
      (!payload.exp || payload.exp > nowSec - 60) &&
      (!expectedIssuer || payload.iss === expectedIssuer)
    ) {
      const uid = String(payload.user_id || payload.sub || "firebase_user").slice(0, 64);
      return { ok: true, clientId: `uid:${uid}` };
    }
    return { ok: false, statusCode: 401, code: "INVALID_BEARER_TOKEN", clientId: "unauthorized" };
  }

  if (config.allowUnauthenticatedDev) {
    return { ok: true, clientId: "dev_local" };
  }

  return { ok: false, statusCode: 401, code: "AUTHENTICATION_REQUIRED", clientId: "anonymous" };
}

export function validateChatPayload(body, config, { requireModel = true } = {}) {
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return { ok: false, error: "Request body must be a JSON object" };
  }

  const model = typeof body.model === "string" ? body.model.trim() : "";
  if (requireModel && !ALLOWED_MODELS.has(model)) {
    return { ok: false, error: `Unsupported or disallowed model: ${model || "empty"}` };
  }

  if (!Array.isArray(body.messages) || body.messages.length === 0 || body.messages.length > 16) {
    return { ok: false, error: "messages must be a non-empty array with at most 16 turns" };
  }

  let totalTextLength = 0;
  const sanitizedMessages = [];
  for (const msg of body.messages) {
    if (!msg || typeof msg !== "object") {
      return { ok: false, error: "Each message must be an object" };
    }
    const role = typeof msg.role === "string" ? msg.role.trim() : "";
    if (!["system", "user", "assistant"].includes(role)) {
      return { ok: false, error: `Unsupported message role: ${role}` };
    }
    if (typeof msg.content === "string") {
      const text = msg.content.trim();
      if (!text) {
        return { ok: false, error: "Message content must not be empty" };
      }
      totalTextLength += text.length;
      sanitizedMessages.push({ role, content: text });
    } else if (Array.isArray(msg.content) && msg.content.length > 0 && msg.content.length <= 4) {
      const parts = [];
      for (const part of msg.content) {
        if (!part || typeof part !== "object") {
          return { ok: false, error: "Invalid content part" };
        }
        if (part.type === "text" && typeof part.text === "string" && part.text.trim()) {
          totalTextLength += part.text.length;
          parts.push({ type: "text", text: part.text });
        } else if (
          part.type === "image_url" &&
          part.image_url &&
          typeof part.image_url.url === "string" &&
          (part.image_url.url.startsWith("data:image/jpeg;base64,") ||
            part.image_url.url.startsWith("data:image/png;base64,"))
        ) {
          if (part.image_url.url.length > 1_500_000) {
            return { ok: false, error: "Inline image exceeds 1.5MB cap" };
          }
          parts.push({ type: "image_url", image_url: { url: part.image_url.url } });
        } else {
          return { ok: false, error: "Unsupported multimodal part" };
        }
      }
      sanitizedMessages.push({ role, content: parts });
    } else {
      return { ok: false, error: "Message content must be a string or bounded multimodal array" };
    }
  }

  if (totalTextLength > 32_000) {
    return { ok: false, error: "Prompt exceeds 32,000 character safety limit" };
  }

  const requestedMaxTokens = Number.isFinite(body.max_tokens)
    ? Math.trunc(body.max_tokens)
    : Math.min(1536, config.maxTokensCap);
  const maxTokens = Math.max(64, Math.min(config.maxTokensCap, requestedMaxTokens));
  const temperature = Number.isFinite(body.temperature)
    ? Math.max(0, Math.min(1, Number(body.temperature)))
    : 0.1;

  const payload = {
    model,
    messages: sanitizedMessages,
    stream: false,
    max_tokens: maxTokens
  };
  if (model !== "openai/gpt-6.3-astra") {
    payload.temperature = temperature;
  }

  if (body.response_format && typeof body.response_format === "object") {
    payload.response_format = body.response_format;
  }

  return { ok: true, payload };
}

export function diagnoseOpenRouter402(rawErrorMessage, parsedJson = null) {
  const safeMsg = redactSecrets(rawErrorMessage || parsedJson?.error?.message || "");
  const lower = safeMsg.toLowerCase();
  const affordMatch = lower.match(/can only afford\s+(\d+)/i);
  const affordableTokens = affordMatch ? Number.parseInt(affordMatch[1], 10) : null;

  if (lower.includes("key limit") || lower.includes("spend limit") || lower.includes("spending limit")) {
    return {
      code: "OPENROUTER_KEY_LIMIT_EXCEEDED",
      affordableTokens: null,
      requiresCreditTopUp: false,
      summary: safeMsg || "OpenRouter API key spending limit exceeded"
    };
  }

  if (affordableTokens !== null && Number.isFinite(affordableTokens)) {
    return {
      code: affordableTokens >= MIN_AFFORDABLE_TOKENS_FOR_SINGLE_ADJUST
        ? "OPENROUTER_MAX_TOKENS_EXCEEDS_CREDITS"
        : "OPENROUTER_INSUFFICIENT_CREDITS",
      affordableTokens,
      requiresCreditTopUp: affordableTokens < MIN_AFFORDABLE_TOKENS_FOR_SINGLE_ADJUST,
      summary: safeMsg || `Insufficient credits (can afford ${affordableTokens} tokens)`
    };
  }

  return {
    code: "OPENROUTER_INSUFFICIENT_CREDITS",
    affordableTokens: null,
    requiresCreditTopUp: true,
    summary: safeMsg || "Insufficient credits on OpenRouter account"
  };
}

function defaultTelemetryLogger(entry) {
  if (process.env.NODE_ENV === "test") return;
  console.log(JSON.stringify(entry));
}

function extractTextContent(parsedJson) {
  const rawContent = parsedJson?.choices?.[0]?.message?.content;
  if (typeof rawContent === "string") return rawContent.trim();
  if (Array.isArray(rawContent)) {
    return rawContent
      .map((part) => (typeof part === "string" ? part : part?.text || ""))
      .filter(Boolean)
      .join("\n")
      .trim();
  }
  return "";
}

async function executeUpstreamOpenRouterCall({
  payload,
  config,
  fetchFn,
  requestId,
  parallelBatchId = null,
  logger = defaultTelemetryLogger
}) {
  const startTimeMs = Date.now();
  const startTimeIso = new Date(startTimeMs).toISOString();

  let upstreamRes;
  let rawText = "";
  try {
    upstreamRes = await fetchFn(OPENROUTER_CHAT_URL, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${config.openRouterApiKey}`,
        "Content-Type": "application/json",
        "HTTP-Referer": "https://siprex.app",
        "X-Title": "Siprex Training Assistant"
      },
      body: JSON.stringify(payload)
    });
    rawText = await upstreamRes.text();
  } catch (err) {
    const endTimeMs = Date.now();
    const latencyMs = Math.max(0, endTimeMs - startTimeMs);
    const telemetry = {
      type: "openrouter_request",
      requestId,
      parallelBatchId,
      modelId: payload.model,
      provider: "openrouter",
      startTimeIso,
      endTimeIso: new Date(endTimeMs).toISOString(),
      startTimeMs,
      endTimeMs,
      httpStatus: 502,
      status: "FAILED",
      responseTimeMs: latencyMs,
      errorCode: "UPSTREAM_UNREACHABLE",
      tokenUsage: { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 },
      costUsd: 0
    };
    logger(telemetry);
    return {
      ok: false,
      statusCode: 502,
      headers: {
        "Content-Type": "application/json",
        "X-Siprex-Request-Id": requestId,
        "X-Siprex-Latency-Ms": String(latencyMs)
      },
      body: {
        request_id: requestId,
        error: { code: "UPSTREAM_UNREACHABLE", message: redactSecrets(err?.message || "Failed to reach OpenRouter upstream") }
      },
      telemetry
    };
  }

  const endTimeMs = Date.now();
  const latencyMs = Math.max(0, endTimeMs - startTimeMs);
  const retryAfterHeader = upstreamRes.headers?.get?.("retry-after");
  const parsedRetryAfter = retryAfterHeader ? Number.parseInt(retryAfterHeader, 10) : NaN;
  const responseHeaders = {
    "Content-Type": "application/json",
    "X-Siprex-Request-Id": requestId,
    "X-Siprex-Latency-Ms": String(latencyMs)
  };
  if (Number.isFinite(parsedRetryAfter) && parsedRetryAfter > 0) {
    responseHeaders["Retry-After"] = String(Math.min(RETRY_AFTER_MAX_SECONDS, parsedRetryAfter));
  }

  let parsedJson = null;
  try {
    parsedJson = rawText ? JSON.parse(rawText) : null;
  } catch {
    parsedJson = null;
  }

  if (!upstreamRes.ok) {
    const rawMsg = parsedJson?.error?.message || `Upstream returned HTTP ${upstreamRes.status}`;
    const safeMessage = redactSecrets(rawMsg).slice(0, 300);
    let errCode = `OPENROUTER_HTTP_${upstreamRes.status}`;
    let extraErrorFields = {};

    if (upstreamRes.status === 402) {
      const diag402 = diagnoseOpenRouter402(safeMessage, parsedJson);
      errCode = diag402.code;
      extraErrorFields = {
        requires_credit_top_up: diag402.requiresCreditTopUp,
        affordable_tokens: diag402.affordableTokens
      };
    }

    const telemetry = {
      type: "openrouter_request",
      requestId,
      parallelBatchId,
      modelId: payload.model,
      provider: parsedJson?.provider || "openrouter",
      startTimeIso,
      endTimeIso: new Date(endTimeMs).toISOString(),
      startTimeMs,
      endTimeMs,
      httpStatus: upstreamRes.status,
      status: "FAILED",
      responseTimeMs: latencyMs,
      errorCode: errCode,
      tokenUsage: { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 },
      costUsd: 0
    };
    logger(telemetry);

    return {
      ok: false,
      statusCode: upstreamRes.status,
      headers: responseHeaders,
      body: {
        request_id: requestId,
        error: {
          code: errCode,
          message: safeMessage,
          ...extraErrorFields
        }
      },
      telemetry
    };
  }

  const content = extractTextContent(parsedJson);
  if (!content) {
    const telemetry = {
      type: "openrouter_request",
      requestId,
      parallelBatchId,
      modelId: payload.model,
      provider: parsedJson?.provider || "openrouter",
      startTimeIso,
      endTimeIso: new Date(endTimeMs).toISOString(),
      startTimeMs,
      endTimeMs,
      httpStatus: 502,
      status: "FAILED",
      responseTimeMs: latencyMs,
      errorCode: "EMPTY_UPSTREAM_CHOICE",
      tokenUsage: { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 },
      costUsd: 0
    };
    logger(telemetry);
    return {
      ok: false,
      statusCode: 502,
      headers: responseHeaders,
      body: {
        request_id: requestId,
        error: {
          code: "EMPTY_UPSTREAM_CHOICE",
          message: "Upstream response omitted choices[0].message.content"
        }
      },
      telemetry
    };
  }

  const usage = parsedJson?.usage || {};
  const tokenUsage = {
    prompt_tokens: Number(usage.prompt_tokens || 0),
    completion_tokens: Number(usage.completion_tokens || 0),
    total_tokens: Number(usage.total_tokens || 0)
  };
  const costUsd = Number(usage.cost || 0);
  const providerName = parsedJson?.provider || "openrouter";

  const telemetry = {
    type: "openrouter_request",
    requestId,
    parallelBatchId,
    modelId: parsedJson?.model || payload.model,
    provider: providerName,
    startTimeIso,
    endTimeIso: new Date(endTimeMs).toISOString(),
    startTimeMs,
    endTimeMs,
    httpStatus: 200,
    status: "SUCCESS",
    responseTimeMs: latencyMs,
    errorCode: null,
    tokenUsage,
    costUsd
  };
  logger(telemetry);

  return {
    ok: true,
    statusCode: 200,
    headers: responseHeaders,
    body: {
      request_id: requestId,
      id: parsedJson?.id || null,
      model: parsedJson?.model || payload.model,
      provider: providerName,
      latency_ms: latencyMs,
      choices: [
        {
          index: 0,
          message: {
            role: "assistant",
            content
          }
        }
      ],
      usage: {
        ...tokenUsage,
        cost: costUsd
      }
    },
    telemetry
  };
}

export async function handleProxyRequest({
  headers,
  body,
  remoteAddress,
  config,
  limiter,
  fetchFn = fetch,
  logger = defaultTelemetryLogger,
  parallelBatchId = null
}) {
  const requestId = crypto.randomUUID();
  const authResult = await verifyClientRequest(headers, config);
  if (!authResult.ok) {
    return {
      statusCode: authResult.statusCode,
      headers: { "Content-Type": "application/json", "X-Siprex-Request-Id": requestId },
      body: { request_id: requestId, error: { code: authResult.code, message: "Authentication failed" } }
    };
  }

  if (!config.openRouterApiKey) {
    return {
      statusCode: 503,
      headers: { "Content-Type": "application/json", "X-Siprex-Request-Id": requestId },
      body: {
        request_id: requestId,
        error: {
          code: "OPENROUTER_KEY_NOT_CONFIGURED",
          message: "Server OpenRouter secret is not configured in environment/Secret Manager"
        }
      }
    };
  }

  const clientKey = `${authResult.clientId}:${remoteAddress || "unknown"}`;
  const limitResult = limiter.checkAndConsume(clientKey);
  if (!limitResult.allowed) {
    const errCode = limitResult.code === "DAILY_BUDGET_CAP_REACHED"
      ? "SERVER_DAILY_BUDGET_CAP_REACHED"
      : limitResult.code;
    return {
      statusCode: limitResult.statusCode,
      headers: {
        "Content-Type": "application/json",
        "Retry-After": String(limitResult.retryAfterSeconds),
        "X-Siprex-Request-Id": requestId
      },
      body: {
        request_id: requestId,
        error: {
          code: errCode,
          message: errCode === "SERVER_DAILY_BUDGET_CAP_REACHED"
            ? "Server daily spend protection cap reached"
            : "Request limit reached"
        }
      }
    };
  }

  const validation = validateChatPayload(body, config);
  if (!validation.ok) {
    return {
      statusCode: 400,
      headers: { "Content-Type": "application/json", "X-Siprex-Request-Id": requestId },
      body: { request_id: requestId, error: { code: "BAD_REQUEST", message: validation.error } }
    };
  }

  let outcome = await executeUpstreamOpenRouterCall({
    payload: validation.payload,
    config,
    fetchFn,
    requestId,
    parallelBatchId,
    logger
  });

  // Bounded single adjust ONLY when OpenRouter explicitly states a smaller max_tokens is affordable (>= 512)
  if (
    !outcome.ok &&
    outcome.statusCode === 402 &&
    outcome.body?.error?.code === "OPENROUTER_MAX_TOKENS_EXCEEDS_CREDITS" &&
    Number.isFinite(outcome.body?.error?.affordable_tokens) &&
    outcome.body.error.affordable_tokens >= MIN_AFFORDABLE_TOKENS_FOR_SINGLE_ADJUST &&
    outcome.body.error.affordable_tokens < validation.payload.max_tokens
  ) {
    const adjustedPayload = {
      ...validation.payload,
      max_tokens: outcome.body.error.affordable_tokens
    };
    outcome = await executeUpstreamOpenRouterCall({
      payload: adjustedPayload,
      config,
      fetchFn,
      requestId: `${requestId}-adj`,
      parallelBatchId,
      logger
    });
  }

  if (outcome.ok && outcome.body?.usage?.cost) {
    limiter.recordUsageCost(outcome.body.usage.cost);
  }

  return {
    statusCode: outcome.statusCode,
    headers: outcome.headers,
    body: outcome.body,
    telemetry: outcome.telemetry
  };
}

export async function handleParallelChatRequest({
  headers,
  body,
  remoteAddress,
  config,
  limiter,
  fetchFn = fetch,
  logger = defaultTelemetryLogger
}) {
  const batchId = crypto.randomUUID();
  const authResult = await verifyClientRequest(headers, config);
  if (!authResult.ok) {
    return {
      statusCode: authResult.statusCode,
      headers: { "Content-Type": "application/json", "X-Siprex-Batch-Id": batchId },
      body: { batch_id: batchId, error: { code: authResult.code, message: "Authentication failed" } }
    };
  }

  if (!config.openRouterApiKey) {
    return {
      statusCode: 503,
      headers: { "Content-Type": "application/json", "X-Siprex-Batch-Id": batchId },
      body: {
        batch_id: batchId,
        error: {
          code: "OPENROUTER_KEY_NOT_CONFIGURED",
          message: "Server OpenRouter secret is not configured in environment/Secret Manager"
        }
      }
    };
  }

  const clientKey = `${authResult.clientId}:${remoteAddress || "unknown"}`;
  const limitResult = limiter.checkAndConsume(clientKey);
  if (!limitResult.allowed) {
    return {
      statusCode: limitResult.statusCode,
      headers: {
        "Content-Type": "application/json",
        "Retry-After": String(limitResult.retryAfterSeconds),
        "X-Siprex-Batch-Id": batchId
      },
      body: {
        batch_id: batchId,
        error: {
          code: limitResult.code,
          message: "Request limit reached"
        }
      }
    };
  }

  const validation = validateChatPayload(body, config, { requireModel: false });
  if (!validation.ok) {
    return {
      statusCode: 400,
      headers: { "Content-Type": "application/json", "X-Siprex-Batch-Id": batchId },
      body: { batch_id: batchId, error: { code: "BAD_REQUEST", message: validation.error } }
    };
  }

  const hydrogenPayload = {
    ...validation.payload,
    model: "google/gemini-4-hydrogen",
    temperature: Number.isFinite(body?.temperature) ? Math.max(0, Math.min(1, Number(body.temperature))) : 0.1
  };
  const astraPayload = {
    model: "openai/gpt-6.3-astra",
    messages: validation.payload.messages,
    stream: false,
    max_tokens: validation.payload.max_tokens
  };

  let activeConcurrency = 0;
  let maxObservedConcurrency = 0;

  const runModel = async (payload) => {
    activeConcurrency += 1;
    if (activeConcurrency > maxObservedConcurrency) {
      maxObservedConcurrency = activeConcurrency;
    }
    try {
      const reqId = `${batchId}-${payload.model.split("/").pop()}`;
      return await executeUpstreamOpenRouterCall({
        payload,
        config,
        fetchFn,
        requestId: reqId,
        parallelBatchId: batchId,
        logger
      });
    } finally {
      activeConcurrency -= 1;
    }
  };

  const [hydrogenRes, astraRes] = await Promise.all([
    runModel(hydrogenPayload),
    runModel(astraPayload)
  ]);

  if (hydrogenRes.ok && hydrogenRes.body?.usage?.cost) {
    limiter.recordUsageCost(hydrogenRes.body.usage.cost);
  }
  if (astraRes.ok && astraRes.body?.usage?.cost) {
    limiter.recordUsageCost(astraRes.body.usage.cost);
  }

  const hLog = hydrogenRes.telemetry;
  const aLog = astraRes.telemetry;
  const timestampsOverlapped =
    Math.max(hLog.startTimeMs, aLog.startTimeMs) < Math.min(hLog.endTimeMs, aLog.endTimeMs);
  const parallelExecution = maxObservedConcurrency >= 2 || timestampsOverlapped;

  const proofLog = {
    type: "parallel_execution_proof",
    batchId,
    lines: [
      `gemini-4-hydrogen: ${hydrogenRes.ok ? "SUCCESS" : "FAILED"}`,
      `gpt-6.3-astra: ${astraRes.ok ? "SUCCESS" : "FAILED"}`,
      `parallel_execution: ${parallelExecution}`
    ],
    parallel_execution: parallelExecution
  };
  logger(proofLog);

  const overallStatus = hydrogenRes.ok || astraRes.ok
    ? 200
    : (hydrogenRes.statusCode === 402 || astraRes.statusCode === 402 ? 402 : 502);

  return {
    statusCode: overallStatus,
    headers: { "Content-Type": "application/json", "X-Siprex-Batch-Id": batchId },
    body: {
      batch_id: batchId,
      parallel_execution: parallelExecution,
      proof: proofLog.lines,
      results: {
        "google/gemini-4-hydrogen": hydrogenRes.ok
          ? { ok: true, status: 200, data: hydrogenRes.body, telemetry: hLog }
          : { ok: false, status: hydrogenRes.statusCode, error: hydrogenRes.body.error, telemetry: hLog },
        "openai/gpt-6.3-astra": astraRes.ok
          ? { ok: true, status: 200, data: astraRes.body, telemetry: aLog }
          : { ok: false, status: astraRes.statusCode, error: astraRes.body.error, telemetry: aLog }
      }
    }
  };
}

export async function handleCreditsStatusRequest({ headers, config, fetchFn = fetch }) {
  const authResult = await verifyClientRequest(headers, config);
  if (!authResult.ok) {
    return {
      statusCode: authResult.statusCode,
      headers: { "Content-Type": "application/json" },
      body: { ok: false, error: { code: authResult.code, message: "Authentication failed" } }
    };
  }

  if (!config.openRouterApiKey) {
    return {
      statusCode: 503,
      headers: { "Content-Type": "application/json" },
      body: {
        ok: false,
        configured: false,
        keyValid: false,
        allowedModels: Array.from(ALLOWED_MODELS),
        error: {
          code: "OPENROUTER_KEY_NOT_CONFIGURED",
          message: "OPENROUTER_API_KEY is not configured on backend"
        }
      }
    };
  }

  try {
    const res = await fetchFn(OPENROUTER_KEY_INFO_URL, {
      method: "GET",
      headers: {
        Authorization: `Bearer ${config.openRouterApiKey}`,
        Accept: "application/json"
      }
    });
    const raw = await res.text();
    let json = null;
    try {
      json = raw ? JSON.parse(raw) : null;
    } catch {
      json = null;
    }

    if (!res.ok) {
      return {
        statusCode: res.status,
        headers: { "Content-Type": "application/json" },
        body: {
          ok: false,
          configured: true,
          keyValid: res.status !== 401 && res.status !== 403,
          allowedModels: Array.from(ALLOWED_MODELS),
          error: {
            code: `OPENROUTER_HTTP_${res.status}`,
            message: redactSecrets(json?.error?.message || `HTTP ${res.status}`)
          }
        }
      };
    }

    const data = json?.data || json || {};
    const limitRemaining = typeof data.limit_remaining === "number" ? data.limit_remaining : null;
    const usage = typeof data.usage === "number" ? data.usage : null;
    const hasCredits = limitRemaining === null ? true : limitRemaining > 0;

    return {
      statusCode: 200,
      headers: { "Content-Type": "application/json" },
      body: {
        ok: true,
        configured: true,
        keyValid: true,
        hasCredits,
        limitRemainingUsd: limitRemaining,
        usageUsd: usage,
        isFreeTier: Boolean(data.is_free_tier),
        allowedModels: Array.from(ALLOWED_MODELS)
      }
    };
  } catch (err) {
    return {
      statusCode: 502,
      headers: { "Content-Type": "application/json" },
      body: {
        ok: false,
        configured: true,
        keyValid: null,
        allowedModels: Array.from(ALLOWED_MODELS),
        error: {
          code: "UPSTREAM_UNREACHABLE",
          message: redactSecrets(err?.message || "Failed to query OpenRouter key status")
        }
      }
    };
  }
}
