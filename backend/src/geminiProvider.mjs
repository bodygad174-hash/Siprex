import { REASON_CODES, redactSecrets } from "./zeroCostPolicy.mjs";

/**
 * Known Gemini Developer API models eligible under Google AI Studio Free Tier when billing is disabled.
 * Any model requiring a paid billing account or not in verified free-tier families is rejected.
 */
const VERIFIED_FREE_TIER_MODEL_PREFIXES = [
  "gemini-2.5-flash",
  "gemini-2.5-flash-lite",
  "gemini-2.0-flash",
  "gemini-2.0-flash-lite",
  "gemini-1.5-flash",
  "gemini-1.5-flash-8b"
];

const BLOCKED_PAID_OR_NON_FREE_KEYWORDS = [
  "ultra",
  "pro-exp-paid",
  "veo",
  "imagen",
  "embedding",
  "aqa",
  "bison",
  "gecko"
];

export function normalizeGeminiModel(rawModel, nowIso = new Date().toISOString()) {
  if (!rawModel || typeof rawModel !== "object") return null;
  const fullName = String(rawModel.name || "").trim();
  if (!fullName) return null;
  const shortId = fullName.startsWith("models/") ? fullName.slice("models/".length) : fullName;
  const methods = Array.isArray(rawModel.supportedGenerationMethods)
    ? rawModel.supportedGenerationMethods.map((m) => String(m))
    : [];

  const lower = shortId.toLowerCase();
  const supportsVision = !lower.includes("gemma") && methods.includes("generateContent");
  const inputTokenLimit = Number(rawModel.inputTokenLimit || 0) || 0;
  const outputTokenLimit = Number(rawModel.outputTokenLimit || 0) || 0;

  const caps = ["GENERAL_CHAT", "CODING", "CODE_GENERATION", "CODE_DEBUGGING", "REASONING", "MATHEMATICS", "MULTILINGUAL", "SHORT_ANSWERS", "LONG_EXPLANATIONS", "STRUCTURED_OUTPUT"];
  if (supportsVision) caps.push("IMAGE_UNDERSTANDING");
  if (inputTokenLimit >= 32768) caps.push("DOCUMENT_LONG_CONTEXT");
  if (methods.includes("generateContent")) caps.push("TOOL_CALLING");

  return {
    id: shortId,
    resourceName: fullName,
    name: String(rawModel.displayName || shortId),
    description: String(rawModel.description || ""),
    providerId: "gemini",
    inputTokenLimit,
    outputTokenLimit,
    contextLength: inputTokenLimit,
    maxCompletionTokens: outputTokenLimit,
    supportedGenerationMethods: methods,
    inputModalities: supportsVision ? ["text", "image"] : ["text"],
    outputModalities: ["text"],
    supportsTools: true,
    supportsStructuredOutputs: true,
    supportsStreaming: true,
    capabilities: caps,
    pricing: { prompt: "0", completion: "0", tier: "GEMINI_DEVELOPER_FREE_TIER" },
    available: methods.includes("generateContent"),
    lastVerifiedAt: nowIso
  };
}

export function validateGeminiFreeTierEligibility(model, config, taskContext = {}) {
  if (!config || config.billingEnabled || !config.freeOnly) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.BILLING_DISABLED_BY_POLICY,
      reason: "Billing must remain disabled under strict zero-cost policy"
    };
  }
  if (!model || !model.available) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODEL_UNAVAILABLE,
      reason: "Gemini model does not support generateContent"
    };
  }
  const lower = String(model.id || "").toLowerCase();
  if (BLOCKED_PAID_OR_NON_FREE_KEYWORDS.some((kw) => lower.includes(kw))) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.PAID_MODEL_BLOCKED,
      reason: `Gemini model ${model.id} blocked (requires paid tier or non-chat modality)`
    };
  }
  const matchesVerifiedFreeFamily = VERIFIED_FREE_TIER_MODEL_PREFIXES.some(
    (prefix) => lower === prefix || lower.startsWith(`${prefix}-`)
  );
  if (!matchesVerifiedFreeFamily) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
      reason: `Gemini model ${model.id} is not in verified Free Tier family allowlist`
    };
  }
  if (taskContext.requiresImage && !model.inputModalities.includes("image")) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODALITY_UNSUPPORTED,
      reason: "Gemini model lacks image input capability"
    };
  }
  return {
    eligible: true,
    priceVerifiedZero: true,
    reasonCode: "VERIFIED_FREE_TIER",
    reason: "Verified Google Gemini Developer API Free Tier model (no billing)"
  };
}

function toGeminiContents(messages) {
  const systemParts = [];
  const contents = [];
  for (const msg of messages) {
    if (msg.role === "system") {
      if (typeof msg.content === "string") systemParts.push({ text: msg.content });
      continue;
    }
    const role = msg.role === "assistant" ? "model" : "user";
    const parts = [];
    if (typeof msg.content === "string") {
      parts.push({ text: msg.content });
    } else if (Array.isArray(msg.content)) {
      for (const p of msg.content) {
        if (p.type === "text" && p.text) {
          parts.push({ text: p.text });
        } else if (p.type === "image_url" && p.image_url?.url) {
          const match = p.image_url.url.match(/^data:(image\/[a-zA-Z0-9+.-]+);base64,(.+)$/);
          if (match) {
            parts.push({ inlineData: { mimeType: match[1], data: match[2] } });
          }
        }
      }
    }
    contents.push({ role, parts });
  }
  return { systemInstruction: systemParts.length ? { parts: systemParts } : undefined, contents };
}

export function createGeminiDirectAdapter({ config, storage, fetchFn = fetch, nowFn = () => Date.now() }) {
  const cacheKey = "catalog:gemini:v1";

  return {
    providerId: "gemini",
    displayName: "Google Gemini Developer API (Free Tier)",
    async refreshCatalog({ force = false } = {}) {
      if (!config.geminiApiKey) return null;
      const existing = await storage.getJson(cacheKey);
      const now = nowFn();
      if (!force && existing && now - existing.fetchedAtMs < config.catalogTtlMs) {
        return existing;
      }

      const res = await fetchFn(`${config.geminiBaseUrl}/models`, {
        method: "GET",
        headers: {
          Accept: "application/json",
          "x-goog-api-key": config.geminiApiKey
        }
      });
      const rawText = await res.text();
      if (!res.ok) {
        throw new Error(`Gemini models HTTP ${res.status}: ${redactSecrets(rawText).slice(0, 200)}`);
      }
      const parsed = rawText ? JSON.parse(rawText) : {};
      const list = Array.isArray(parsed.models) ? parsed.models : [];
      const nowIso = new Date(now).toISOString();

      const verifiedModels = [];
      for (const raw of list) {
        const m = normalizeGeminiModel(raw, nowIso);
        if (!m) continue;
        const check = validateGeminiFreeTierEligibility(m, config, {});
        if (check.eligible) {
          verifiedModels.push({ ...m, priceVerifiedZero: true, eligibilityReason: check.reason });
        }
      }

      // Rank newest Flash models first for efficiency
      verifiedModels.sort((a, b) => {
        const score = (id) =>
          id.startsWith("gemini-2.5-flash-lite") ? 100
            : id.startsWith("gemini-2.5-flash") ? 95
              : id.startsWith("gemini-2.0-flash") ? 80
                : 60;
        return score(b.id) - score(a.id);
      });

      const snapshot = {
        provider: "gemini",
        fetchedAtMs: now,
        fetchedAtIso: nowIso,
        pricingVerifiedAtIso: nowIso,
        totalModelsDiscovered: list.length,
        verifiedFreeModels: verifiedModels
      };
      await storage.putJson(cacheKey, snapshot);
      return snapshot;
    },
    async getAvailableModels({ forceRefresh = false } = {}) {
      if (!config.geminiApiKey) return [];
      const snap = await this.refreshCatalog({ force: forceRefresh });
      return snap?.verifiedFreeModels || [];
    },
    async getModelCapabilities(modelId) {
      const models = await this.getAvailableModels();
      return models.find((m) => m.id === modelId)?.capabilities || [];
    },
    async getModelPricing(modelId) {
      const models = await this.getAvailableModels();
      return models.find((m) => m.id === modelId)?.pricing || null;
    },
    validateFreeEligibility(model, taskContext = {}) {
      return validateGeminiFreeTierEligibility(model, config, taskContext);
    },
    async getProviderStatus() {
      const cached = await storage.getJson(cacheKey);
      return {
        providerId: "gemini",
        configured: Boolean(config.geminiApiKey),
        lastCatalogRefreshAt: cached?.fetchedAtIso || null,
        lastPricingVerifiedAt: cached?.pricingVerifiedAtIso || null,
        verifiedFreeCount: cached?.verifiedFreeModels?.length || 0
      };
    },
    async generateResponse({ model, messages, maxTokens, temperature, responseFormat, timeoutMs = 18_000 }) {
      if (!config.geminiApiKey) {
        return {
          ok: false,
          statusCode: 503,
          errorCode: "GEMINI_NOT_CONFIGURED",
          message: "GEMINI_API_KEY is not configured on backend"
        };
      }
      const target = typeof model === "string" ? (await this.getAvailableModels()).find((m) => m.id === model) : model;
      const check = validateGeminiFreeTierEligibility(target, config, target?.taskContext || {});
      if (!check.eligible) {
        return {
          ok: false,
          statusCode: 403,
          errorCode: check.reasonCode,
          message: check.reason
        };
      }

      const { systemInstruction, contents } = toGeminiContents(messages);
      const generationConfig = {
        maxOutputTokens: Math.min(config.maxTokensCap, maxTokens || 1536),
        temperature: Number.isFinite(temperature) ? temperature : 0.1
      };
      if (responseFormat?.type === "json_object") {
        generationConfig.responseMimeType = "application/json";
      }

      const payload = { contents, generationConfig };
      if (systemInstruction) payload.systemInstruction = systemInstruction;

      const started = nowFn();
      const controller = typeof AbortController !== "undefined" ? new AbortController() : null;
      const timer = controller ? setTimeout(() => controller.abort(), timeoutMs) : null;
      try {
        const res = await fetchFn(`${config.geminiBaseUrl}/models/${encodeURIComponent(target.id)}:generateContent`, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-goog-api-key": config.geminiApiKey
          },
          body: JSON.stringify(payload),
          signal: controller?.signal
        });
        const rawText = await res.text();
        const latencyMs = Math.max(0, nowFn() - started);
        const parsed = (() => {
          try {
            return rawText ? JSON.parse(rawText) : null;
          } catch {
            return null;
          }
        })();

        if (!res.ok) {
          const msg = redactSecrets(parsed?.error?.message || `Gemini HTTP ${res.status}`);
          const lower = msg.toLowerCase();
          const retryAfter = Number.parseInt(res.headers?.get?.("retry-after") || "", 10);
          let errCode = `GEMINI_HTTP_${res.status}`;
          if (res.status === 429) errCode = lower.includes("quota") ? "GEMINI_QUOTA_EXCEEDED" : "GEMINI_RATE_LIMITED";
          else if (res.status === 401 || res.status === 403) errCode = lower.includes("billing") ? "GEMINI_BILLING_REQUIRED_BLOCKED" : "GEMINI_AUTH_ERROR";
          else if (res.status === 400) errCode = "GEMINI_BAD_REQUEST";

          return {
            ok: false,
            statusCode: res.status,
            retryAfterSeconds: Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter : null,
            errorCode: errCode,
            message: msg,
            latencyMs
          };
        }

        const candidate = parsed?.candidates?.[0];
        const parts = candidate?.content?.parts || [];
        const content = parts.map((p) => p?.text || "").join("").trim();
        if (!content) {
          return {
            ok: false,
            statusCode: 502,
            errorCode: "EMPTY_GEMINI_RESPONSE",
            message: "Gemini returned empty candidate content",
            latencyMs
          };
        }

        const usageMeta = parsed?.usageMetadata || {};
        return {
          ok: true,
          statusCode: 200,
          providerId: "gemini",
          modelId: target.id,
          content,
          usage: {
            promptTokens: Number(usageMeta.promptTokenCount || 0),
            completionTokens: Number(usageMeta.candidatesTokenCount || 0),
            totalTokens: Number(usageMeta.totalTokenCount || 0),
            costUsd: 0
          },
          latencyMs,
          priceVerifiedZero: true
        };
      } catch (err) {
        const isAbort = err?.name === "AbortError";
        return {
          ok: false,
          statusCode: isAbort ? 504 : 502,
          errorCode: isAbort ? "GEMINI_TIMEOUT" : "GEMINI_UNREACHABLE",
          message: redactSecrets(err?.message || "Gemini request failed"),
          latencyMs: Math.max(0, nowFn() - started)
        };
      } finally {
        if (timer) clearTimeout(timer);
      }
    }
  };
}
