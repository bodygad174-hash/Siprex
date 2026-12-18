import {
  issueDeviceSessionToken,
  verifyClientRequest,
  verifyOwnerAdminRequest
} from "./authAndSecurity.mjs";
import {
  detectTaskRequirements,
  selectBestSingleAndAlternativeModels
} from "./capabilityRouter.mjs";
import { createFutureFreeProviderAdapter } from "./futureProvider.mjs";
import { createGeminiDirectAdapter } from "./geminiProvider.mjs";
import { GlobalQuotaProtector } from "./globalProtector.mjs";
import { createOpenRouterAdapter } from "./openrouterCatalog.mjs";
import {
  buildOwnerDashboardPayload,
  getOwnerProviderToggles,
  handleOwnerToggleProvider
} from "./ownerDashboard.mjs";
import { QuotaManager } from "./quotaManager.mjs";
import {
  REASON_CODES,
  loadWorkerConfig,
  redactSecrets
} from "./zeroCostPolicy.mjs";

function jsonResponse(statusCode, body, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status: statusCode,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...extraHeaders
    }
  });
}

function normalizeHeaders(headersObj) {
  const out = {};
  if (!headersObj) return out;
  if (typeof headersObj.forEach === "function") {
    headersObj.forEach((v, k) => {
      out[k.toLowerCase()] = v;
    });
    return out;
  }
  for (const [k, v] of Object.entries(headersObj)) {
    out[k.toLowerCase()] = Array.isArray(v) ? v[0] : String(v || "");
  }
  return out;
}

function validateMessagesPayload(body, config) {
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return { ok: false, error: "Request body must be a JSON object" };
  }
  if (!Array.isArray(body.messages) || body.messages.length === 0 || body.messages.length > 16) {
    return { ok: false, error: "messages must be a non-empty array with at most 16 turns" };
  }
  let totalChars = 0;
  const sanitized = [];
  for (const msg of body.messages) {
    const role = typeof msg?.role === "string" ? msg.role.trim() : "";
    if (!["system", "user", "assistant"].includes(role)) {
      return { ok: false, error: `Invalid message role: ${role}` };
    }
    if (typeof msg.content === "string") {
      const text = msg.content.trim();
      if (!text) return { ok: false, error: "Empty message content" };
      totalChars += text.length;
      sanitized.push({ role, content: text });
    } else if (Array.isArray(msg.content) && msg.content.length > 0 && msg.content.length <= 4) {
      const parts = [];
      for (const p of msg.content) {
        if (p?.type === "text" && typeof p.text === "string" && p.text.trim()) {
          totalChars += p.text.length;
          parts.push({ type: "text", text: p.text });
        } else if (
          p?.type === "image_url" &&
          typeof p?.image_url?.url === "string" &&
          (p.image_url.url.startsWith("data:image/jpeg;base64,") ||
            p.image_url.url.startsWith("data:image/png;base64,"))
        ) {
          if (p.image_url.url.length > 1_500_000) {
            return { ok: false, error: "Inline image exceeds 1.5MB cap" };
          }
          parts.push({ type: "image_url", image_url: { url: p.image_url.url } });
        } else {
          return { ok: false, error: "Unsupported multimodal part" };
        }
      }
      sanitized.push({ role, content: parts });
    } else {
      return { ok: false, error: "Invalid message content format" };
    }
  }
  if (totalChars > 32_000) {
    return { ok: false, error: "Prompt exceeds 32,000 character safety cap" };
  }
  const maxTokens = Math.max(
    64,
    Math.min(config.maxTokensCap, Number.isFinite(body.max_tokens) ? Math.trunc(body.max_tokens) : 1536)
  );
  const temperature = Number.isFinite(body.temperature)
    ? Math.max(0, Math.min(1, Number(body.temperature)))
    : 0.1;

  return {
    ok: true,
    messages: sanitized,
    maxTokens,
    temperature,
    responseFormat: body.response_format && typeof body.response_format === "object" ? body.response_format : null,
    requestedModelId: typeof body.model === "string" && body.model.trim() ? body.model.trim() : null
  };
}

export function createSiprexWorkerApp({
  env = {},
  storage,
  ledgerClient = null,
  fetchFn = fetch,
  nowFn = () => Date.now()
}) {
  const config = loadWorkerConfig(env);
  const protector = new GlobalQuotaProtector({ config, storage, nowFn });
  const quotaManager = new QuotaManager({ config, storage, ledgerClient, nowFn });

  const geminiProvider = createGeminiDirectAdapter({ config, storage, fetchFn, nowFn });
  const openRouterProvider = createOpenRouterAdapter({ config, storage, fetchFn, nowFn });
  const futureProvider = createFutureFreeProviderAdapter({ config });

  const providers = [geminiProvider, openRouterProvider, futureProvider];
  const allowedProviderIds = providers.map((p) => p.providerId);

  async function executeAttempt({ selection, validated, requestId }) {
    const { provider, model } = selection;
    protector.acquireProviderSlot(provider.providerId);
    try {
      const result = await provider.generateResponse({
        model,
        messages: validated.messages,
        maxTokens: validated.maxTokens,
        temperature: validated.temperature,
        responseFormat: validated.responseFormat
      });
      if (result.ok) {
        await protector.recordProviderSuccess(
          provider.providerId,
          result.modelId || model.id,
          result.usage?.totalTokens || 0
        );
      } else {
        await protector.recordProviderFailure(provider.providerId, result);
      }
      return result;
    } finally {
      protector.releaseProviderSlot(provider.providerId);
    }
  }

  return {
    config,
    providers,
    quotaManager,
    protector,
    async fetch(request) {
      const url = new URL(request.url);
      const path = url.pathname;
      const method = request.method.toUpperCase();
      const headers = normalizeHeaders(request.headers);
      const requestId = crypto.randomUUID();

      if (method === "GET" && (path === "/health" || path === "/healthz")) {
        return jsonResponse(200, {
          ok: !config.policyViolation,
          service: "siprex-zero-cost-worker",
          freeOnly: config.freeOnly,
          paidFallbackAllowed: config.paidFallbackAllowed,
          billingEnabled: config.billingEnabled,
          policyViolation: config.policyViolation
        });
      }

      if (config.policyViolation) {
        return jsonResponse(500, {
          ok: false,
          error: {
            code: REASON_CODES.BILLING_DISABLED_BY_POLICY,
            message: config.policyViolationMessage
          }
        });
      }

      let parsedBody = null;
      if (method === "POST") {
        const raw = await request.text();
        if (raw.length > config.maxBodyBytes) {
          return jsonResponse(413, { ok: false, error: { code: "PAYLOAD_TOO_LARGE", message: "Payload limit exceeded" } });
        }
        try {
          parsedBody = raw ? JSON.parse(raw) : {};
        } catch {
          return jsonResponse(400, { ok: false, error: { code: "INVALID_JSON", message: "Malformed JSON body" } });
        }
      }

      // Issue cryptographic signed device session token
      if (method === "POST" && path === "/api/v1/auth/session") {
        const issued = await issueDeviceSessionToken({
          deviceId: parsedBody?.deviceId || headers["x-siprex-device-id"],
          appInstallHash: parsedBody?.appInstallHash || "",
          config,
          nowMs: nowFn()
        });
        if (!issued.ok) {
          return jsonResponse(issued.statusCode, { ok: false, error: { code: issued.code, message: issued.message } });
        }
        return jsonResponse(200, {
          ok: true,
          sessionToken: issued.token,
          userKey: issued.userKey,
          expiresAtEpochSeconds: issued.expiresAtEpochSeconds
        });
      }

      // Owner-Only Management Routes
      if (path.startsWith("/api/v1/owner/")) {
        const ownerAuth = verifyOwnerAdminRequest(headers, config);
        if (!ownerAuth.ok) {
          return jsonResponse(ownerAuth.statusCode, {
            ok: false,
            error: { code: ownerAuth.code, message: ownerAuth.message }
          });
        }
        if (method === "GET" && path === "/api/v1/owner/dashboard") {
          const payload = await buildOwnerDashboardPayload({
            config,
            storage,
            providers,
            protector,
            forceRefresh: url.searchParams.get("refresh") === "true"
          });
          return jsonResponse(200, payload);
        }
        if (method === "POST" && path === "/api/v1/owner/catalog/refresh") {
          const payload = await buildOwnerDashboardPayload({
            config,
            storage,
            providers,
            protector,
            forceRefresh: true
          });
          return jsonResponse(200, payload);
        }
        if (method === "POST" && path === "/api/v1/owner/providers/toggle") {
          const res = await handleOwnerToggleProvider({
            body: parsedBody,
            storage,
            allowedProviderIds
          });
          return jsonResponse(res.statusCode, res.body);
        }
        return jsonResponse(404, { ok: false, error: { code: "NOT_FOUND", message: "Owner route not found" } });
      }

      // Authenticated Public Client Routes
      const auth = await verifyClientRequest(headers, config, nowFn());
      if (!auth.ok) {
        return jsonResponse(
          auth.statusCode,
          { ok: false, request_id: requestId, error: { code: auth.code, message: "Authentication failed" } },
          { "X-Siprex-Request-Id": requestId }
        );
      }

      if (method === "GET" && (path === "/api/v1/status" || path === "/api/v1/credits")) {
        const quota = await quotaManager.getQuotaStatus(auth.userKey);
        const toggles = await getOwnerProviderToggles(storage);
        const providerStatuses = [];
        for (const p of providers) {
          const st = await p.getProviderStatus();
          providerStatuses.push({
            ...st,
            enabledByOwner: toggles[p.providerId] !== false
          });
        }
        return jsonResponse(200, {
          ok: true,
          freeOnly: true,
          paidFallbackAllowed: false,
          billingEnabled: false,
          configured: providerStatuses.some((s) => s.configured),
          quota,
          providers: providerStatuses
        });
      }

      if (method === "GET" && path === "/api/v1/models") {
        const forceRefresh = url.searchParams.get("refresh") === "true";
        const allFreeModels = [];
        for (const p of providers) {
          const models = await p.getAvailableModels({ forceRefresh }).catch(() => []);
          for (const m of models) {
            allFreeModels.push({
              id: m.id,
              name: m.name,
              providerId: m.providerId,
              capabilities: m.capabilities || [],
              contextLength: m.contextLength || 0,
              inputModalities: m.inputModalities || ["text"],
              outputModalities: m.outputModalities || ["text"],
              supportsTools: Boolean(m.supportsTools),
              supportsStructuredOutputs: Boolean(m.supportsStructuredOutputs),
              priceVerifiedZero: true,
              lastVerifiedAt: m.lastVerifiedAt
            });
          }
        }
        return jsonResponse(200, {
          ok: true,
          freeOnly: true,
          totalVerifiedFreeModels: allFreeModels.length,
          models: allFreeModels
        });
      }

      const isSolveRoute = path === "/api/v1/ai/solve" || path === "/api/v1/chat/completions" || path === "/";
      if (method === "POST" && isSolveRoute) {
        // Explicit check: reject client attempts to request paid fallback or paid models
        if (parsedBody?.allowPaidFallback === true || parsedBody?.freeOnly === false) {
          return jsonResponse(403, {
            ok: false,
            request_id: requestId,
            error: {
              code: REASON_CODES.PAID_FALLBACK_BLOCKED,
              message: "Paid models and paid fallback are permanently forbidden under Zero-Cost Policy."
            }
          });
        }

        const remoteIp = (headers["cf-connecting-ip"] || headers["x-forwarded-for"] || "unknown").split(",")[0].trim();
        const rl = protector.checkClientRateLimit(`${auth.userKey}:${remoteIp}`);
        if (!rl.allowed) {
          return jsonResponse(
            429,
            {
              ok: false,
              request_id: requestId,
              error: { code: "CLIENT_RATE_LIMITED", message: "Too many requests per minute" }
            },
            { "Retry-After": String(rl.retryAfterSeconds), "X-Siprex-Request-Id": requestId }
          );
        }

        const validated = validateMessagesPayload(parsedBody, config);
        if (!validated.ok) {
          return jsonResponse(400, {
            ok: false,
            request_id: requestId,
            error: { code: "BAD_REQUEST", message: validated.error }
          });
        }

        const idempotencyKey = (headers["idempotency-key"] || parsedBody?.idempotencyKey || "").trim() || null;
        const reservation = await quotaManager.reserveQuota(auth.userKey, idempotencyKey);

        if (!reservation.allowed) {
          if (reservation.code === "DUPLICATE_IN_FLIGHT") {
            return jsonResponse(409, {
              ok: false,
              request_id: requestId,
              error: { code: "DUPLICATE_REQUEST_IN_FLIGHT", message: "Identical request already in progress" },
              quota: reservation.snapshot
            });
          }
          return jsonResponse(429, {
            ok: false,
            request_id: requestId,
            offlineFallbackRecommended: true,
            error: {
              code: "DAILY_MAX_QUOTA_EXCEEDED",
              message: `Daily maximum cloud allowance (${config.maxDailyQuestionsPerUser}) reached. Switch to Offline AI or wait until UTC reset.`
            },
            quota: reservation.snapshot
          });
        }

        if (reservation.idempotentHit && reservation.cachedResponse) {
          return jsonResponse(
            200,
            {
              ...reservation.cachedResponse,
              idempotentReplay: true,
              quota: await quotaManager.getQuotaStatus(auth.userKey)
            },
            { "X-Siprex-Request-Id": requestId }
          );
        }

        let committed = false;
        try {
          const taskContext = detectTaskRequirements({
            ...parsedBody,
            messages: validated.messages,
            response_format: validated.responseFormat
          });
          const toggles = await getOwnerProviderToggles(storage);
          const selection = await selectBestSingleAndAlternativeModels({
            providers,
            providerEnabledMap: toggles,
            protector,
            taskContext,
            requestedModelId: validated.requestedModelId
          });

          if (!selection.ok) {
            await quotaManager.releaseQuota(auth.userKey, reservation.utcDate, idempotencyKey);
            const quotaSnap = await quotaManager.getQuotaStatus(auth.userKey);
            const statusCode =
              selection.reasonCode === REASON_CODES.PAID_MODEL_BLOCKED ||
              selection.reasonCode === REASON_CODES.MODEL_PRICE_UNVERIFIED
                ? 403
                : 503;
            return jsonResponse(
              statusCode,
              {
                ok: false,
                request_id: requestId,
                offlineFallbackRecommended: true,
                error: {
                  code: selection.reasonCode,
                  message: `No eligible verified-free cloud model available (${selection.reasonCode})`,
                  rejections: selection.rejections
                },
                quota: quotaSnap
              },
              { "X-Siprex-Request-Id": requestId }
            );
          }

          // 1. Primary single-model call (NO parallel spam!)
          const attemptedModels = [selection.primary.model.id];
          let outcome = await executeAttempt({ selection: selection.primary, validated, requestId });

          // 2. At most ONE alternative eligible free model attempt if primary failed
          if (!outcome.ok && selection.alternative && outcome.statusCode !== 400) {
            attemptedModels.push(selection.alternative.model.id);
            outcome = await executeAttempt({ selection: selection.alternative, validated, requestId });
          }

          if (!outcome.ok) {
            // Do NOT deduct user quota on backend/upstream failure!
            await quotaManager.releaseQuota(auth.userKey, reservation.utcDate, idempotencyKey);
            const quotaSnap = await quotaManager.getQuotaStatus(auth.userKey);
            const statusCode = outcome.statusCode >= 400 && outcome.statusCode < 600 ? outcome.statusCode : 502;
            const headersOut = { "X-Siprex-Request-Id": requestId };
            if (outcome.retryAfterSeconds) {
              headersOut["Retry-After"] = String(outcome.retryAfterSeconds);
            }
            return jsonResponse(
              statusCode,
              {
                ok: false,
                request_id: requestId,
                offlineFallbackRecommended: true,
                attemptedModels,
                error: {
                  code: outcome.errorCode || "PROVIDER_FAILED",
                  message: redactSecrets(outcome.message || "Free cloud providers temporarily unavailable")
                },
                quota: quotaSnap
              },
              headersOut
            );
          }

          const successPayload = {
            ok: true,
            request_id: requestId,
            provider: outcome.providerId,
            model: outcome.modelId,
            routingMode: attemptedModels.length > 1 ? "SINGLE_WITH_ONE_FREE_RETRY" : "SINGLE_ROUTE",
            attemptedModels,
            taskCategory: taskContext.category,
            priceVerifiedZero: true,
            latency_ms: outcome.latencyMs,
            choices: [
              {
                index: 0,
                message: {
                  role: "assistant",
                  content: outcome.content
                }
              }
            ],
            usage: outcome.usage
          };

          const updatedQuota = await quotaManager.commitQuota(
            auth.userKey,
            reservation.utcDate,
            idempotencyKey,
            successPayload
          );
          committed = true;

          return jsonResponse(
            200,
            {
              ...successPayload,
              quota: updatedQuota
            },
            {
              "X-Siprex-Request-Id": requestId,
              "X-Siprex-Latency-Ms": String(outcome.latencyMs || 0)
            }
          );
        } catch (err) {
          if (!committed) {
            await quotaManager.releaseQuota(auth.userKey, reservation.utcDate, idempotencyKey).catch(() => {});
          }
          return jsonResponse(
            500,
            {
              ok: false,
              request_id: requestId,
              offlineFallbackRecommended: true,
              error: {
                code: "INTERNAL_WORKER_ERROR",
                message: redactSecrets(err?.message || "Unexpected backend error")
              }
            },
            { "X-Siprex-Request-Id": requestId }
          );
        }
      }

      return jsonResponse(404, { ok: false, error: { code: "NOT_FOUND", message: "Route not found" } });
    }
  };
}
