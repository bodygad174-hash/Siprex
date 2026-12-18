import { REASON_CODES } from "./zeroCostPolicy.mjs";

/**
 * FutureFreeProvider: extensibility adapter for any future zero-cost OpenAI-compatible provider.
 * Remains strictly DISABLED until explicitly configured (baseUrl, modelId, apiKey)
 * AND strictly verified free ($0 prompt/completion/request/image/audio pricing).
 */
export function createFutureFreeProviderAdapter({ config }) {
  const configured = Boolean(
    config.futureProviderApiKey &&
      config.futureProviderBaseUrl &&
      config.futureProviderModelId
  );

  return {
    providerId: "future_free_provider",
    displayName: "Future Free Provider (Reserved Slot)",
    async getAvailableModels() {
      // Disabled unless explicitly configured AND verified zero-cost
      return [];
    },
    async getModelCapabilities() {
      return [];
    },
    async getModelPricing() {
      return null;
    },
    validateFreeEligibility(model) {
      if (!configured) {
        return {
          eligible: false,
          reasonCode: "PROVIDER_NOT_CONFIGURED",
          reason: "Future free provider is disabled until explicitly configured and verified zero-cost"
        };
      }
      if (!model || !model.priceVerifiedZero) {
        return {
          eligible: false,
          reasonCode: REASON_CODES.MODEL_PRICE_UNVERIFIED,
          reason: "Future provider model pricing is not verified as $0.00"
        };
      }
      return { eligible: true, priceVerifiedZero: true, reasonCode: "VERIFIED_FREE" };
    },
    async getProviderStatus() {
      return {
        providerId: "future_free_provider",
        configured,
        enabled: false,
        lastCatalogRefreshAt: null,
        lastPricingVerifiedAt: null,
        verifiedFreeCount: 0,
        note: configured
          ? "Configured but held disabled pending explicit zero-cost verification hook"
          : "Disabled by default (no credentials configured)"
      };
    },
    async generateResponse() {
      return {
        ok: false,
        statusCode: 503,
        errorCode: "FUTURE_PROVIDER_DISABLED",
        message: "FutureFreeProvider is disabled until configured and verified free"
      };
    }
  };
}
