import { CAPABILITY_CATEGORIES, REASON_CODES } from "./zeroCostPolicy.mjs";

export function detectTaskRequirements(body = {}) {
  const messages = Array.isArray(body.messages) ? body.messages : [];
  let requiresImage = Boolean(body.requiresImage);
  let totalChars = 0;
  let combinedText = "";

  for (const m of messages) {
    if (typeof m?.content === "string") {
      totalChars += m.content.length;
      combinedText += " " + m.content;
    } else if (Array.isArray(m?.content)) {
      for (const p of m.content) {
        if (p?.type === "text" && typeof p.text === "string") {
          totalChars += p.text.length;
          combinedText += " " + p.text;
        } else if (p?.type === "image_url") {
          requiresImage = true;
        }
      }
    }
  }

  const lower = combinedText.toLowerCase();
  const explicitCategory = CAPABILITY_CATEGORIES.includes(body.taskCategory) ? body.taskCategory : null;

  let category = explicitCategory;
  if (!category) {
    if (requiresImage) {
      category = "IMAGE_UNDERSTANDING";
    } else if (totalChars > 12000) {
      category = "DOCUMENT_LONG_CONTEXT";
    } else if (/debug|traceback|exception|nullpointer|syntax error|fix.*bug|error:|خطأ|تصحيح/.test(lower)) {
      category = "CODE_DEBUGGING";
    } else if (/write (?:a |the )?(?:function|class|program|code)|implement|اكتب كود|دالة/.test(lower)) {
      category = "CODE_GENERATION";
    } else if (/```|function |def |class |public static|console\.log|printf|std::|import |select .* from/i.test(combinedText)) {
      category = "CODING";
    } else if (/prove|calculate|equation|integral|matrix|probability|math|معادلة|احسب/.test(lower)) {
      category = "MATHEMATICS";
    } else if (/why|compare|reason|analyze|step by step|لماذا|اشرح|قارن/.test(lower)) {
      category = "REASONING";
    } else if (/[\u0600-\u06FF]/.test(combinedText)) {
      category = "MULTILINGUAL";
    } else {
      category = "GENERAL_CHAT";
    }
  }

  return {
    category,
    requiresImage,
    requiresTools: Boolean(body.requiresTools || (Array.isArray(body.tools) && body.tools.length > 0)),
    requiresStructuredOutput: Boolean(body.response_format || /json/i.test(lower)),
    minContextTokens: totalChars > 12000 ? 32768 : 4096
  };
}

export function scoreModelForTask(model, taskContext) {
  let score = 0;
  const caps = new Set(model.capabilities || []);

  if (caps.has(taskContext.category)) score += 45;
  if (taskContext.category === "CODE_DEBUGGING" || taskContext.category === "CODE_GENERATION") {
    if (caps.has("CODING")) score += 25;
  }
  if (taskContext.requiresImage && caps.has("IMAGE_UNDERSTANDING")) score += 30;
  if (taskContext.requiresStructuredOutput && model.supportsStructuredOutputs) score += 15;
  if (taskContext.requiresTools && model.supportsTools) score += 15;
  if (model.contextLength >= 32768) score += 10;
  if (model.isFreeRouter) score -= 5; // Prefer concrete verified-free models before generic openrouter/free router

  const lowerId = String(model.id || "").toLowerCase();
  if (/qwen.*coder|deepseek|gemini-2\.5-flash/.test(lowerId)) score += 20;
  if (/coder/.test(lowerId) && (taskContext.category === "CODING" || taskContext.category === "CODE_GENERATION" || taskContext.category === "CODE_DEBUGGING")) {
    score += 25;
  }
  if (model.providerId === "gemini") score += 10; // Direct Google Gemini Free Tier has low latency & reliable JSON

  return score;
}

/**
 * Selects the single best verified-free model (and at most 1 eligible alternative from another provider).
 * NEVER picks unverified, paid, or incompatible models.
 */
export async function selectBestSingleAndAlternativeModels({
  providers,
  providerEnabledMap,
  protector,
  taskContext,
  requestedModelId = null,
  forceCatalogRefresh = false
}) {
  const candidates = [];
  const rejections = [];

  for (const provider of providers) {
    const enabled = providerEnabledMap?.[provider.providerId] !== false;
    if (!enabled) {
      rejections.push({ providerId: provider.providerId, reasonCode: "PROVIDER_DISABLED_BY_OWNER" });
      continue;
    }

    const canCall = await protector.canCallProvider(provider.providerId);
    if (!canCall.allowed) {
      rejections.push({
        providerId: provider.providerId,
        reasonCode: canCall.reasonCode,
        retryAfterSeconds: canCall.retryAfterSeconds || null
      });
      continue;
    }

    let models = [];
    try {
      models = await provider.getAvailableModels({ forceRefresh: forceCatalogRefresh });
    } catch (err) {
      rejections.push({
        providerId: provider.providerId,
        reasonCode: "CATALOG_FETCH_FAILED",
        reason: err?.message || "Failed to load models"
      });
      continue;
    }

    for (const model of models) {
      if (requestedModelId && model.id !== requestedModelId) continue;
      const eligibility = provider.validateFreeEligibility(model, taskContext);
      if (!eligibility.eligible) {
        rejections.push({
          providerId: provider.providerId,
          modelId: model.id,
          reasonCode: eligibility.reasonCode,
          reason: eligibility.reason
        });
        continue;
      }
      candidates.push({
        provider,
        model,
        eligibility,
        score: scoreModelForTask(model, taskContext)
      });
    }

    if (requestedModelId && typeof provider.getRejectedModelReason === "function") {
      const rej = await provider.getRejectedModelReason(requestedModelId).catch(() => null);
      if (rej) {
        rejections.push({
          providerId: provider.providerId,
          modelId: requestedModelId,
          reasonCode: rej.reasonCode,
          reason: rej.reason
        });
      }
    }
  }

  candidates.sort((a, b) => b.score - a.score);

  if (candidates.length === 0) {
    const blockedPaid = rejections.some((r) => r.reasonCode === REASON_CODES.PAID_MODEL_BLOCKED);
    const unverified = rejections.some((r) => r.reasonCode === REASON_CODES.MODEL_PRICE_UNVERIFIED);
    const reasonCode = requestedModelId
      ? blockedPaid
        ? REASON_CODES.PAID_MODEL_BLOCKED
        : unverified
          ? REASON_CODES.MODEL_PRICE_UNVERIFIED
          : REASON_CODES.NO_ELIGIBLE_FREE_MODEL
      : REASON_CODES.NO_ELIGIBLE_FREE_MODEL;
    return {
      ok: false,
      reasonCode,
      primary: null,
      alternative: null,
      rejections
    };
  }

  const primary = candidates[0];
  // Select at most 1 alternative: prefer another provider first, otherwise second-best model
  const alternative =
    candidates.find((c) => c.provider.providerId !== primary.provider.providerId) ||
    candidates.find((c) => c.model.id !== primary.model.id) ||
    null;

  return {
    ok: true,
    primary,
    alternative,
    rejections
  };
}
