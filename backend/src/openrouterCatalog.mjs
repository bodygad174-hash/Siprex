import { CAPABILITY_CATEGORIES, REASON_CODES, redactSecrets } from "./zeroCostPolicy.mjs";

const PRICING_FIELDS = [
  "prompt",
  "completion",
  "request",
  "image",
  "audio",
  "input_cache_read",
  "input_cache_write",
  "web_search",
  "internal_reasoning"
];

/**
 * Parses a price field strictly:
 * Only exact numeric 0 / "0" / "0.0" is considered verified free.
 * Missing, null, empty, NaN, "-1" (dynamic router unknown), or >0 are NEVER silently accepted as free.
 */
export function parseStrictZeroPriceField(rawValue, { allowMissing = false } = {}) {
  if (rawValue === undefined || rawValue === null || rawValue === "") {
    return allowMissing ? { known: true, isZero: true, numeric: 0 } : { known: false, isZero: false, numeric: null };
  }
  if (typeof rawValue === "boolean" || typeof rawValue === "object") {
    return { known: false, isZero: false, numeric: null };
  }
  const num = Number(rawValue);
  if (!Number.isFinite(num)) {
    return { known: false, isZero: false, numeric: null };
  }
  if (num < 0) {
    // OpenRouter uses "-1" for dynamic/unknown router pricing such as openrouter/auto
    return { known: false, isZero: false, numeric: num };
  }
  if (num === 0) {
    return { known: true, isZero: true, numeric: 0 };
  }
  return { known: true, isZero: false, numeric: num };
}

export function inferCapabilitiesFromOpenRouterModel(model) {
  const id = String(model.id || "").toLowerCase();
  const name = String(model.name || "").toLowerCase();
  const desc = String(model.description || "").toLowerCase();
  const text = `${id} ${name} ${desc}`;
  const inputMods = new Set((model.inputModalities || []).map((m) => String(m).toLowerCase()));
  const supportedParams = new Set((model.supportedParameters || []).map((p) => String(p).toLowerCase()));

  const caps = new Set(["GENERAL_CHAT", "SHORT_ANSWERS"]);

  if (
    /coder|code|codellama|deepseek|qwen.*coder|starcoder|devstral|programming|software|debug/.test(text) ||
    Number(model.contextLength || 0) >= 8192
  ) {
    caps.add("CODING");
    caps.add("CODE_GENERATION");
    caps.add("CODE_DEBUGGING");
  }
  if (/reason|thinking|r1|qwq|o1|o3|logic|flash|gemini|deepseek/.test(text) || supportedParams.has("reasoning")) {
    caps.add("REASONING");
    caps.add("MATHEMATICS");
    caps.add("LONG_EXPLANATIONS");
  }
  if (inputMods.has("image")) {
    caps.add("IMAGE_UNDERSTANDING");
  }
  if (Number(model.contextLength || 0) >= 32768) {
    caps.add("DOCUMENT_LONG_CONTEXT");
    caps.add("LONG_EXPLANATIONS");
  }
  if (/qwen|gemini|gemma|llama|mistral|command|multilingual|arabic|translate/.test(text)) {
    caps.add("MULTILINGUAL");
  }
  if (model.supportsTools || supportedParams.has("tools")) {
    caps.add("TOOL_CALLING");
  }
  if (model.supportsStructuredOutputs || supportedParams.has("response_format") || supportedParams.has("structured_outputs")) {
    caps.add("STRUCTURED_OUTPUT");
  }

  return Array.from(caps).filter((c) => CAPABILITY_CATEGORIES.includes(c));
}

export function normalizeOpenRouterModel(rawModel, nowIso = new Date().toISOString()) {
  if (!rawModel || typeof rawModel !== "object") return null;
  const id = String(rawModel.id || "").trim();
  if (!id) return null;

  const arch = rawModel.architecture && typeof rawModel.architecture === "object" ? rawModel.architecture : {};
  const topProvider =
    rawModel.top_provider && typeof rawModel.top_provider === "object" ? rawModel.top_provider : {};
  const supportedParameters = Array.isArray(rawModel.supported_parameters)
    ? rawModel.supported_parameters.map((p) => String(p))
    : [];
  const inputModalities = Array.isArray(arch.input_modalities)
    ? arch.input_modalities.map((m) => String(m).toLowerCase())
    : typeof arch.modality === "string" && arch.modality.includes("->")
      ? arch.modality.split("->")[0].split("+").map((s) => s.trim().toLowerCase()).filter(Boolean)
      : [];
  const outputModalities = Array.isArray(arch.output_modalities)
    ? arch.output_modalities.map((m) => String(m).toLowerCase())
    : typeof arch.modality === "string" && arch.modality.includes("->")
      ? arch.modality.split("->")[1].split("+").map((s) => s.trim().toLowerCase()).filter(Boolean)
      : [];

  const pricing = rawModel.pricing && typeof rawModel.pricing === "object" ? { ...rawModel.pricing } : null;
  const contextLength = Number(rawModel.context_length || topProvider.context_length || 0) || 0;
  const maxCompletionTokens = Number(topProvider.max_completion_tokens || 0) || 0;

  const normalized = {
    id,
    name: String(rawModel.name || id),
    description: String(rawModel.description || ""),
    providerId: "openrouter",
    providerSlug: id.includes("/") ? id.split("/")[0] : "openrouter",
    pricing,
    contextLength,
    maxCompletionTokens,
    inputModalities,
    outputModalities,
    supportedParameters,
    supportsTools: supportedParameters.includes("tools"),
    supportsStructuredOutputs:
      supportedParameters.includes("response_format") || supportedParameters.includes("structured_outputs"),
    supportsStreaming: rawModel.supports_streaming !== false,
    architecture: {
      modality: arch.modality || null,
      tokenizer: arch.tokenizer || null,
      instructType: arch.instruct_type || null
    },
    isFreeRouter: id === "openrouter/free",
    available: rawModel.disabled !== true && rawModel.available !== false,
    lastVerifiedAt: nowIso
  };

  normalized.capabilities = inferCapabilitiesFromOpenRouterModel(normalized);
  return normalized;
}

/**
 * Strictly validates that an OpenRouter model is verified 100% zero-cost and matches task requirements.
 * NEVER assumes `:free` suffix guarantees $0 pricing.
 */
export function validateOpenRouterFreeEligibility(model, taskContext = {}) {
  if (!model || typeof model !== "object") {
    return { eligible: false, reasonCode: REASON_CODES.MODEL_UNAVAILABLE, reason: "Model metadata missing" };
  }
  if (!model.available) {
    return { eligible: false, reasonCode: REASON_CODES.MODEL_UNAVAILABLE, reason: "Model marked unavailable" };
  }

  // Explicitly block known paid/dynamic variable routers like openrouter/auto
  if (model.id === "openrouter/auto" || model.id === "openrouter/auto-code") {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
      reason: "Dynamic paid/variable routers cannot guarantee zero-cost execution"
    };
  }

  if (!model.pricing || typeof model.pricing !== "object") {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
      reason: "Pricing object missing or null"
    };
  }

  // Prompt and completion MUST be explicitly present and strictly 0
  const promptCheck = parseStrictZeroPriceField(model.pricing.prompt, { allowMissing: false });
  const completionCheck = parseStrictZeroPriceField(model.pricing.completion, { allowMissing: false });

  if (!promptCheck.known || !completionCheck.known) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
      reason: "Prompt or completion pricing missing, null, or dynamic (-1)"
    };
  }
  if (!promptCheck.isZero || !completionCheck.isZero) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.PAID_MODEL_BLOCKED,
      reason: `Non-zero token pricing detected (prompt=${promptCheck.numeric}, completion=${completionCheck.numeric})`
    };
  }

  // Verify every other pricing key (both known fields and any extra keys) is zero if present
  const allPricingKeys = new Set([...PRICING_FIELDS, ...Object.keys(model.pricing)]);
  for (const field of allPricingKeys) {
    if (field === "prompt" || field === "completion") continue;
    const rawVal = model.pricing[field];
    if (rawVal === undefined) continue;
    // Allow null only when explicitly omitted; if key exists and is null, treat conservatively as unverified if critical (request/image/audio)
    if (rawVal === null) {
      if (field === "request" || field === "image" || field === "audio") {
        return {
          eligible: false,
          reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
          reason: `Pricing field pricing.${field} is null`
        };
      }
      continue;
    }
    const check = parseStrictZeroPriceField(rawVal, { allowMissing: false });
    if (!check.known) {
      return {
        eligible: false,
        reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
        reason: `Pricing field pricing.${field} could not be verified`
      };
    }
    if (!check.isZero) {
      return {
        eligible: false,
        reasonCode: REASON_CODES.PAID_MODEL_BLOCKED,
        reason: `Non-zero charge in pricing.${field}=${check.numeric}`
      };
    }
  }

  // Verify OpenRouter Free Router (`openrouter/free`) explicitly has zero pricing & compatible modalities
  if (model.isFreeRouter && model.id !== "openrouter/free") {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
      reason: "Unrecognized free router identifier"
    };
  }

  // Task & Modality checks
  const inputMods = model.inputModalities || [];
  const outputMods = model.outputModalities || [];

  if (outputMods.length > 0 && !outputMods.includes("text")) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODALITY_UNSUPPORTED,
      reason: "Model does not emit text output"
    };
  }
  if (taskContext.requiresImage && !inputMods.includes("image")) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODALITY_UNSUPPORTED,
      reason: "Model does not support image input"
    };
  }
  if (!taskContext.requiresImage && inputMods.length > 0 && !inputMods.includes("text")) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODALITY_UNSUPPORTED,
      reason: "Model does not accept text input"
    };
  }
  if (taskContext.requiresTools && !model.supportsTools) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODALITY_UNSUPPORTED,
      reason: "Model does not support tool calling"
    };
  }
  if (taskContext.requiresStructuredOutput && !model.supportsStructuredOutputs) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODALITY_UNSUPPORTED,
      reason: "Model does not support structured JSON outputs"
    };
  }
  if (taskContext.minContextTokens && model.contextLength > 0 && model.contextLength < taskContext.minContextTokens) {
    return {
      eligible: false,
      reasonCode: REASON_CODES.MODALITY_UNSUPPORTED,
      reason: `Context length ${model.contextLength} below required ${taskContext.minContextTokens}`
    };
  }

  return {
    eligible: true,
    priceVerifiedZero: true,
    reasonCode: "VERIFIED_FREE",
    reason: model.isFreeRouter
      ? "Verified OpenRouter Free Router ($0.00 verified)"
      : "All pricing fields strictly verified equal to $0.00"
  };
}

export class OpenRouterCatalogService {
  constructor({ config, storage, fetchFn = fetch, nowFn = () => Date.now() }) {
    this.config = config;
    this.storage = storage;
    this.fetchFn = fetchFn;
    this.nowFn = nowFn;
    this.cacheKey = "catalog:openrouter:v1";
  }

  async refreshCatalog({ force = false } = {}) {
    const existing = await this.storage.getJson(this.cacheKey);
    const now = this.nowFn();
    if (!force && existing && now - existing.fetchedAtMs < this.config.catalogTtlMs) {
      return existing;
    }

    const headers = { Accept: "application/json" };
    if (this.config.openRouterApiKey) {
      headers.Authorization = `Bearer ${this.config.openRouterApiKey}`;
    }

    const res = await this.fetchFn(`${this.config.openRouterBaseUrl}/models`, {
      method: "GET",
      headers
    });
    const rawText = await res.text();
    if (!res.ok) {
      throw new Error(`OpenRouter catalog HTTP ${res.status}: ${redactSecrets(rawText).slice(0, 200)}`);
    }

    const parsed = rawText ? JSON.parse(rawText) : {};
    const list = Array.isArray(parsed.data) ? parsed.data : [];
    const nowIso = new Date(now).toISOString();

    const normalized = [];
    const rejected = [];
    for (const raw of list) {
      const m = normalizeOpenRouterModel(raw, nowIso);
      if (!m) continue;
      const check = validateOpenRouterFreeEligibility(m, {});
      if (check.eligible) {
        normalized.push({ ...m, priceVerifiedZero: true, eligibilityReason: check.reason });
      } else {
        rejected.push({ id: m.id, reasonCode: check.reasonCode, reason: check.reason });
      }
    }

    const snapshot = {
      provider: "openrouter",
      fetchedAtMs: now,
      fetchedAtIso: nowIso,
      pricingVerifiedAtIso: nowIso,
      totalModelsDiscovered: list.length,
      verifiedFreeModels: normalized,
      rejectedCount: rejected.length,
      rejectedSample: rejected.slice(0, 20),
      rejectedById: Object.fromEntries(rejected.map((r) => [r.id, r]))
    };
    await this.storage.putJson(this.cacheKey, snapshot);
    return snapshot;
  }

  async getCachedOrRefresh({ force = false } = {}) {
    return this.refreshCatalog({ force });
  }
}

export function createOpenRouterAdapter({ config, storage, fetchFn = fetch, nowFn = () => Date.now() }) {
  const catalogService = new OpenRouterCatalogService({ config, storage, fetchFn, nowFn });

  return {
    providerId: "openrouter",
    displayName: "OpenRouter (Dynamic Verified Free)",
    async getAvailableModels({ forceRefresh = false } = {}) {
      if (!config.openRouterApiKey) return [];
      const snap = await catalogService.getCachedOrRefresh({ force: forceRefresh });
      return snap.verifiedFreeModels || [];
    },
    async getRejectedModelReason(modelId) {
      if (!modelId || !config.openRouterApiKey) return null;
      const snap = await catalogService.getCachedOrRefresh({ force: false });
      return snap.rejectedById?.[modelId] || null;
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
      return validateOpenRouterFreeEligibility(model, taskContext);
    },
    async getProviderStatus() {
      const cached = await storage.getJson(catalogService.cacheKey);
      return {
        providerId: "openrouter",
        configured: Boolean(config.openRouterApiKey),
        lastCatalogRefreshAt: cached?.fetchedAtIso || null,
        lastPricingVerifiedAt: cached?.pricingVerifiedAtIso || null,
        verifiedFreeCount: cached?.verifiedFreeModels?.length || 0
      };
    },
    async generateResponse({ model, messages, maxTokens, temperature, responseFormat, timeoutMs = 18_000 }) {
      if (!config.openRouterApiKey) {
        return {
          ok: false,
          statusCode: 503,
          errorCode: "OPENROUTER_NOT_CONFIGURED",
          message: "OPENROUTER_API_KEY is not configured on backend"
        };
      }
      const models = await this.getAvailableModels();
      const target = models.find((m) => m.id === model.id || m.id === model);
      const check = validateOpenRouterFreeEligibility(target, model.taskContext || {});
      if (!check.eligible) {
        return {
          ok: false,
          statusCode: 403,
          errorCode: check.reasonCode,
          message: check.reason
        };
      }

      const started = nowFn();
      const controller = typeof AbortController !== "undefined" ? new AbortController() : null;
      const timer = controller ? setTimeout(() => controller.abort(), timeoutMs) : null;
      try {
        const body = {
          model: target.id,
          messages,
          stream: false,
          max_tokens: Math.min(config.maxTokensCap, maxTokens || 1536)
        };
        if (target.supportedParameters.includes("temperature") && Number.isFinite(temperature)) {
          body.temperature = temperature;
        }
        if (responseFormat && target.supportsStructuredOutputs) {
          body.response_format = responseFormat;
        }

        const res = await fetchFn(`${config.openRouterBaseUrl}/chat/completions`, {
          method: "POST",
          headers: {
            Authorization: `Bearer ${config.openRouterApiKey}`,
            "Content-Type": "application/json",
            "HTTP-Referer": "https://siprex.app",
            "X-Title": "Siprex Zero-Cost AI"
          },
          body: JSON.stringify(body),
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
          const retryAfter = Number.parseInt(res.headers?.get?.("retry-after") || "", 10);
          return {
            ok: false,
            statusCode: res.status,
            retryAfterSeconds: Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter : null,
            errorCode: res.status === 402 ? REASON_CODES.PAID_MODEL_BLOCKED : `OPENROUTER_HTTP_${res.status}`,
            message: redactSecrets(parsed?.error?.message || `OpenRouter HTTP ${res.status}`),
            latencyMs
          };
        }

        const rawContent = parsed?.choices?.[0]?.message?.content;
        const content =
          typeof rawContent === "string"
            ? rawContent.trim()
            : Array.isArray(rawContent)
              ? rawContent.map((p) => (typeof p === "string" ? p : p?.text || "")).join("\n").trim()
              : "";
        if (!content) {
          return {
            ok: false,
            statusCode: 502,
            errorCode: "EMPTY_UPSTREAM_RESPONSE",
            message: "OpenRouter returned empty content",
            latencyMs
          };
        }

        const usage = parsed?.usage || {};
        return {
          ok: true,
          statusCode: 200,
          providerId: "openrouter",
          modelId: parsed?.model || target.id,
          content,
          usage: {
            promptTokens: Number(usage.prompt_tokens || 0),
            completionTokens: Number(usage.completion_tokens || 0),
            totalTokens: Number(usage.total_tokens || 0),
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
          errorCode: isAbort ? "UPSTREAM_TIMEOUT" : "UPSTREAM_UNREACHABLE",
          message: redactSecrets(err?.message || "OpenRouter request failed"),
          latencyMs: Math.max(0, nowFn() - started)
        };
      } finally {
        if (timer) clearTimeout(timer);
      }
    }
  };
}
