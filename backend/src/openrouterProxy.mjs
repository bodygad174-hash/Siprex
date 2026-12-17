import { ALLOWED_MODELS, OPENROUTER_CHAT_URL } from "./config.mjs";

const RETRY_AFTER_MAX_SECONDS = 300;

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

export function validateChatPayload(body, config) {
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return { ok: false, error: "Request body must be a JSON object" };
  }

  const model = typeof body.model === "string" ? body.model.trim() : "";
  if (!ALLOWED_MODELS.has(model)) {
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
    : 2048;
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

export async function handleProxyRequest({ headers, body, remoteAddress, config, limiter, fetchFn = fetch }) {
  const authResult = await verifyClientRequest(headers, config);
  if (!authResult.ok) {
    return {
      statusCode: authResult.statusCode,
      headers: { "Content-Type": "application/json" },
      body: { error: { code: authResult.code, message: "Authentication failed" } }
    };
  }

  if (!config.openRouterApiKey) {
    return {
      statusCode: 503,
      headers: { "Content-Type": "application/json" },
      body: {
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
        "Retry-After": String(limitResult.retryAfterSeconds)
      },
      body: {
        error: {
          code: limitResult.code,
          message: "Request limit reached"
        }
      }
    };
  }

  const validation = validateChatPayload(body, config);
  if (!validation.ok) {
    return {
      statusCode: 400,
      headers: { "Content-Type": "application/json" },
      body: { error: { code: "BAD_REQUEST", message: validation.error } }
    };
  }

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
      body: JSON.stringify(validation.payload)
    });
    rawText = await upstreamRes.text();
  } catch {
    return {
      statusCode: 502,
      headers: { "Content-Type": "application/json" },
      body: { error: { code: "UPSTREAM_UNREACHABLE", message: "Failed to reach OpenRouter upstream" } }
    };
  }

  const retryAfterHeader = upstreamRes.headers?.get?.("retry-after");
  const parsedRetryAfter = retryAfterHeader ? Number.parseInt(retryAfterHeader, 10) : NaN;
  const responseHeaders = { "Content-Type": "application/json" };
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
    const safeMessage =
      (parsedJson?.error?.message && String(parsedJson.error.message).replace(/sk-or-[a-zA-Z0-9_-]+/g, "[REDACTED]")) ||
      `Upstream returned HTTP ${upstreamRes.status}`;
    return {
      statusCode: upstreamRes.status,
      headers: responseHeaders,
      body: {
        error: {
          code: `OPENROUTER_HTTP_${upstreamRes.status}`,
          message: safeMessage.slice(0, 300)
        }
      }
    };
  }

  const content = parsedJson?.choices?.[0]?.message?.content;
  if (typeof content !== "string" || !content.trim()) {
    return {
      statusCode: 502,
      headers: responseHeaders,
      body: {
        error: {
          code: "EMPTY_UPSTREAM_CHOICE",
          message: "Upstream response omitted choices[0].message.content"
        }
      }
    };
  }

  const usage = parsedJson?.usage || {};
  const costUsd = Number(usage.cost || 0);
  limiter.recordUsageCost(costUsd);

  return {
    statusCode: 200,
    headers: responseHeaders,
    body: {
      id: parsedJson.id || null,
      model: parsedJson.model || validation.payload.model,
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
        prompt_tokens: Number(usage.prompt_tokens || 0),
        completion_tokens: Number(usage.completion_tokens || 0),
        total_tokens: Number(usage.total_tokens || 0),
        cost: costUsd
      }
    }
  };
}
