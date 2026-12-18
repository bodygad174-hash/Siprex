import { REASON_CODES, ZERO_COST_POLICY } from "./zeroCostPolicy.mjs";

const OWNER_TOGGLES_KEY = "owner:provider_toggles:v1";

export async function getOwnerProviderToggles(storage) {
  const saved = (await storage.getJson(OWNER_TOGGLES_KEY)) || {};
  return {
    gemini: saved.gemini !== false,
    openrouter: saved.openrouter !== false,
    future_free_provider: false // Always disabled unless explicitly implemented & verified free
  };
}

export async function handleOwnerToggleProvider({ body, storage, allowedProviderIds }) {
  if (!body || typeof body !== "object") {
    return { statusCode: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "JSON body required" } } };
  }
  if (body.enablePaidModels === true || body.allowPaidFallback === true || body.billingEnabled === true) {
    return {
      statusCode: 403,
      body: {
        ok: false,
        error: {
          code: REASON_CODES.PAID_MODEL_BLOCKED,
          message: "Enabling paid models, paid fallbacks, or billing is permanently forbidden by Zero-Cost Policy."
        }
      }
    };
  }
  const providerId = String(body.providerId || "").trim();
  const enabled = Boolean(body.enabled);
  if (!allowedProviderIds.includes(providerId)) {
    return { statusCode: 400, body: { ok: false, error: { code: "UNKNOWN_PROVIDER", message: `Unknown provider: ${providerId}` } } };
  }
  if (providerId === "future_free_provider" && enabled) {
    return {
      statusCode: 403,
      body: {
        ok: false,
        error: {
          code: "FUTURE_PROVIDER_UNVERIFIED",
          message: "FutureFreeProvider cannot be enabled until configured and verified zero-cost."
        }
      }
    };
  }

  const current = await getOwnerProviderToggles(storage);
  const next = { ...current, [providerId]: enabled };
  await storage.putJson(OWNER_TOGGLES_KEY, next);
  return {
    statusCode: 200,
    body: {
      ok: true,
      toggles: next
    }
  };
}

export async function buildOwnerDashboardPayload({ config, storage, providers, protector, forceRefresh = false }) {
  const toggles = await getOwnerProviderToggles(storage);
  const aggregate = await protector.getAggregateSnapshot();

  const providerSummaries = [];
  for (const provider of providers) {
    let models = [];
    let refreshError = null;
    try {
      models = await provider.getAvailableModels({ forceRefresh });
    } catch (err) {
      refreshError = err?.message || "Catalog refresh failed";
    }
    const status = await provider.getProviderStatus();
    const health = aggregate.providerHealth?.[provider.providerId] || { status: status.configured ? "STANDBY" : "UNCONFIGURED" };

    providerSummaries.push({
      providerId: provider.providerId,
      displayName: provider.displayName,
      configured: status.configured,
      enabledByOwner: toggles[provider.providerId] !== false,
      healthStatus: health.status || "STANDBY",
      suspendedUntilMs: health.suspendedUntilMs || 0,
      lastCatalogRefreshAt: status.lastCatalogRefreshAt,
      lastPricingVerifiedAt: status.lastPricingVerifiedAt,
      verifiedFreeModelCount: models.length,
      refreshError,
      verifiedFreeModels: models.slice(0, 30).map((m) => ({
        id: m.id,
        name: m.name,
        capabilities: m.capabilities || [],
        contextLength: m.contextLength || 0,
        inputModalities: m.inputModalities || ["text"],
        outputModalities: m.outputModalities || ["text"],
        priceVerifiedZero: true
      }))
    });
  }

  // Explicitly never include raw API keys, secrets, or tokens
  return {
    ok: true,
    policy: {
      freeOnly: true,
      paidFallbackAllowed: false,
      billingEnabled: false,
      normalDailyLimitPerUser: config.normalDailyQuestionsPerUser,
      maxDailyLimitPerUser: config.maxDailyQuestionsPerUser,
      globalDailyRequestCap: config.globalDailyRequestCap,
      perProviderConcurrencyCap: config.perProviderConcurrencyCap,
      constants: ZERO_COST_POLICY
    },
    usage: {
      utcDate: aggregate.utcDate,
      globalRequestsToday: aggregate.globalRequestsToday,
      globalSuccessesToday: aggregate.globalSuccessesToday,
      globalTokensToday: aggregate.globalTokensToday,
      requestsByProvider: aggregate.requestsByProvider
    },
    recentErrors: aggregate.recentErrors,
    providers: providerSummaries
  };
}
