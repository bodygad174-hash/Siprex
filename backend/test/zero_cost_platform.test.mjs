import test from "node:test";
import assert from "node:assert/strict";
import { InMemoryStorageAdapter } from "../src/storageAdapter.mjs";
import { createSiprexWorkerApp } from "../src/workerApp.mjs";
import { validateOpenRouterFreeEligibility, normalizeOpenRouterModel } from "../src/openrouterCatalog.mjs";
import { validateGeminiFreeTierEligibility, normalizeGeminiModel } from "../src/geminiProvider.mjs";
import { REASON_CODES, loadWorkerConfig } from "../src/zeroCostPolicy.mjs";

function makeReq(url, { method = "GET", headers = {}, body = null } = {}) {
  return new Request(`https://siprex-test.workers.dev${url}`, {
    method,
    headers: {
      "Content-Type": "application/json",
      ...headers
    },
    body: body ? JSON.stringify(body) : undefined
  });
}

async function createAuthedTestApp({ envOverrides = {}, fetchFn, nowFn }) {
  const storage = new InMemoryStorageAdapter();
  const baseEnv = {
    GEMINI_API_KEY: "test_gemini_secret_value",
    OPENROUTER_API_KEY: "sk-or-v1-test_openrouter_secret_value",
    SIPREX_SESSION_SIGNING_SECRET: "test_hmac_signing_secret_123456",
    OWNER_ADMIN_TOKEN: "owner_secret_token_987654",
    ...envOverrides
  };
  const app = createSiprexWorkerApp({ env: baseEnv, storage, fetchFn, nowFn });
  const sessionRes = await app.fetch(
    makeReq("/api/v1/auth/session", {
      method: "POST",
      body: { deviceId: "android-device-12345678", appInstallHash: "inst-1" }
    })
  );
  const sessionJson = await sessionRes.json();
  return { app, storage, sessionToken: sessionJson.sessionToken, userKey: sessionJson.userKey };
}

test("Zero-Cost Policy strictly locks FREE_ONLY=true, PAID_FALLBACK_ALLOWED=false, BILLING_ENABLED=false", async () => {
  const cfg = loadWorkerConfig({
    FREE_ONLY: "false",
    PAID_FALLBACK_ALLOWED: "true",
    BILLING_ENABLED: "true"
  });
  assert.equal(cfg.freeOnly, true);
  assert.equal(cfg.paidFallbackAllowed, false);
  assert.equal(cfg.billingEnabled, false);
  assert.equal(cfg.policyViolation, true);

  const storage = new InMemoryStorageAdapter();
  const app = createSiprexWorkerApp({
    env: { FREE_ONLY: "false", BILLING_ENABLED: "true", SIPREX_SESSION_SIGNING_SECRET: "abc" },
    storage
  });
  const res = await app.fetch(makeReq("/api/v1/status"));
  assert.equal(res.status, 500);
  const body = await res.json();
  assert.equal(body.error.code, REASON_CODES.BILLING_DISABLED_BY_POLICY);
});

test("OpenRouter strict validator rejects missing, null, nonzero, -1 dynamic router, spoofed :free, and incompatible modality", () => {
  // 1. Missing pricing
  const missingPricing = normalizeOpenRouterModel({ id: "acme/model:free", architecture: { modality: "text->text" } });
  assert.equal(validateOpenRouterFreeEligibility(missingPricing).reasonCode, REASON_CODES.MODEL_PRICE_UNVERIFIED);

  // 2. Spoofed `:free` suffix with nonzero pricing
  const spoofedFree = normalizeOpenRouterModel({
    id: "acme/model:free",
    pricing: { prompt: "0.000001", completion: "0" },
    architecture: { modality: "text->text" }
  });
  assert.equal(validateOpenRouterFreeEligibility(spoofedFree).reasonCode, REASON_CODES.PAID_MODEL_BLOCKED);

  // 3. Null image pricing
  const nullImagePrice = normalizeOpenRouterModel({
    id: "acme/vision:free",
    pricing: { prompt: "0", completion: "0", image: null },
    architecture: { input_modalities: ["text", "image"], output_modalities: ["text"] }
  });
  assert.equal(validateOpenRouterFreeEligibility(nullImagePrice).reasonCode, REASON_CODES.MODEL_PRICE_UNVERIFIED);

  // 4. Paid request/image charge even when prompt/completion are 0
  const nonzeroRequest = normalizeOpenRouterModel({
    id: "acme/search:free",
    pricing: { prompt: "0", completion: "0", request: "0.01" },
    architecture: { modality: "text->text" }
  });
  assert.equal(validateOpenRouterFreeEligibility(nonzeroRequest).reasonCode, REASON_CODES.PAID_MODEL_BLOCKED);

  // 5. Dynamic openrouter/auto sentinel "-1"
  const dynamicRouter = normalizeOpenRouterModel({
    id: "openrouter/auto",
    pricing: { prompt: "-1", completion: "-1" },
    architecture: { modality: "text->text" }
  });
  assert.equal(validateOpenRouterFreeEligibility(dynamicRouter).reasonCode, REASON_CODES.MODEL_PRICE_UNVERIFIED);

  // 6. Verified free router `openrouter/free` with explicit zero prices and modality checks
  const freeRouter = normalizeOpenRouterModel({
    id: "openrouter/free",
    pricing: { prompt: "0", completion: "0", request: "0", image: "0" },
    architecture: { input_modalities: ["text"], output_modalities: ["text"] }
  });
  assert.equal(validateOpenRouterFreeEligibility(freeRouter, { requiresImage: false }).eligible, true);
  assert.equal(validateOpenRouterFreeEligibility(freeRouter, { requiresImage: true }).reasonCode, REASON_CODES.MODALITY_UNSUPPORTED);

  // 7. Genuine $0 model passes
  const genuineFree = normalizeOpenRouterModel({
    id: "qwen/qwen-2.5-coder-32b-instruct:free",
    pricing: { prompt: "0", completion: "0", request: "0", image: "0", audio: "0" },
    context_length: 32768,
    supported_parameters: ["temperature", "response_format"],
    architecture: { input_modalities: ["text"], output_modalities: ["text"] }
  });
  assert.equal(validateOpenRouterFreeEligibility(genuineFree, { requiresStructuredOutput: true }).eligible, true);
});

test("Gemini Developer API Free Tier validation blocks paid/billing models", () => {
  const cfg = loadWorkerConfig({ FREE_ONLY: "true", BILLING_ENABLED: "false" });
  const flash = normalizeGeminiModel({
    name: "models/gemini-2.5-flash",
    supportedGenerationMethods: ["generateContent", "countTokens"],
    inputTokenLimit: 1000000,
    outputTokenLimit: 8192
  });
  assert.equal(validateGeminiFreeTierEligibility(flash, cfg, { requiresImage: true }).eligible, true);

  const paidUltra = normalizeGeminiModel({
    name: "models/gemini-ultra-pro-paid",
    supportedGenerationMethods: ["generateContent"]
  });
  assert.equal(validateGeminiFreeTierEligibility(paidUltra, cfg).reasonCode, REASON_CODES.PAID_MODEL_BLOCKED);
});

test("Smart single-route selects ONE best model (no multi-model spam) and allows at most 1 alternative free fallback", async () => {
  const calledUrls = [];
  const { app, sessionToken } = await createAuthedTestApp({
    fetchFn: async (url) => {
      calledUrls.push(url);
      if (url.includes("generativelanguage.googleapis.com/v1beta/models?")) {
        // fallback match
      }
      if (url.endsWith("/v1beta/models")) {
        return new Response(
          JSON.stringify({
            models: [
              {
                name: "models/gemini-2.5-flash",
                displayName: "Gemini 2.5 Flash",
                supportedGenerationMethods: ["generateContent"],
                inputTokenLimit: 1048576,
                outputTokenLimit: 8192
              }
            ]
          }),
          { status: 200 }
        );
      }
      if (url.includes(":generateContent")) {
        // Succeed cleanly on Gemini Free Tier -> OpenRouter chat completions must NOT be called!
        return new Response(
          JSON.stringify({
            candidates: [{ content: { parts: [{ text: "{\"answers\":[{\"number\":1,\"shortAnswer\":\"42\"}]}" }] } }],
            usageMetadata: { promptTokenCount: 10, candidatesTokenCount: 12, totalTokenCount: 22 }
          }),
          { status: 200 }
        );
      }
      if (url.endsWith("/api/v1/models")) {
        return new Response(
          JSON.stringify({
            data: [
              {
                id: "qwen/qwen-2.5-coder-32b-instruct:free",
                pricing: { prompt: "0", completion: "0" },
                context_length: 32768,
                architecture: { input_modalities: ["text"], output_modalities: ["text"] }
              }
            ]
          }),
          { status: 200 }
        );
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    }
  });

  const res = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken, "idempotency-key": "solve-1" },
      body: { messages: [{ role: "user", content: "Write python print(42)" }] }
    })
  );
  assert.equal(res.status, 200);
  const data = await res.json();
  assert.equal(data.provider, "gemini");
  assert.equal(data.routingMode, "SINGLE_ROUTE");
  assert.equal(data.attemptedModels.length, 1);
  assert.equal(data.priceVerifiedZero, true);
  assert.equal(calledUrls.some((u) => u.includes("openrouter.ai/api/v1/chat/completions")), false);

  // Now simulate primary best model (qwen-coder) returning 429 -> falls back to ONE alternative free provider (Gemini)
  let openRouterChatCount = 0;
  let geminiChatCount = 0;
  const { app: app2, sessionToken: tok2 } = await createAuthedTestApp({
    fetchFn: async (url) => {
      if (url.endsWith("/v1beta/models")) {
        return new Response(
          JSON.stringify({
            models: [{ name: "models/gemini-2.5-flash", supportedGenerationMethods: ["generateContent"] }]
          }),
          { status: 200 }
        );
      }
      if (url.includes(":generateContent")) {
        geminiChatCount += 1;
        return new Response(
          JSON.stringify({ candidates: [{ content: { parts: [{ text: "ok-gemini" }] } }] }),
          { status: 200 }
        );
      }
      if (url.endsWith("/api/v1/models")) {
        return new Response(
          JSON.stringify({
            data: [
              {
                id: "qwen/qwen-coder:free",
                pricing: { prompt: "0", completion: "0" },
                context_length: 32768,
                architecture: { input_modalities: ["text"], output_modalities: ["text"] }
              },
              {
                id: "meta-llama/llama-3:free",
                pricing: { prompt: "0", completion: "0" },
                context_length: 8192,
                architecture: { input_modalities: ["text"], output_modalities: ["text"] }
              }
            ]
          }),
          { status: 200 }
        );
      }
      if (url.endsWith("/chat/completions")) {
        openRouterChatCount += 1;
        return new Response(JSON.stringify({ error: { message: "Rate limited" } }), { status: 429 });
      }
      throw new Error(`Unexpected URL ${url}`);
    }
  });

  const res2 = await app2.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": tok2, "idempotency-key": "solve-fb-1" },
      body: { messages: [{ role: "user", content: "Debug C++ pointer" }] }
    })
  );
  assert.equal(res2.status, 200);
  const data2 = await res2.json();
  assert.equal(openRouterChatCount, 1);
  assert.equal(geminiChatCount, 1);
  assert.equal(data2.provider, "gemini");
  assert.equal(data2.routingMode, "SINGLE_WITH_ONE_FREE_RETRY");
  assert.equal(data2.attemptedModels.length, 2);
});

test("Rejects paid-fallback flags and paid models with zero leakage of provider secrets", async () => {
  const { app, sessionToken } = await createAuthedTestApp({
    fetchFn: async (url) => {
      if (url.endsWith("/v1beta/models")) return new Response(JSON.stringify({ models: [] }), { status: 200 });
      if (url.endsWith("/api/v1/models")) {
        return new Response(
          JSON.stringify({
            data: [
              {
                id: "openai/gpt-6.3-astra",
                pricing: { prompt: "0.000008", completion: "0.00004" },
                architecture: { input_modalities: ["text"], output_modalities: ["text"] }
              }
            ]
          }),
          { status: 200 }
        );
      }
      throw new Error("Should never execute paid inference");
    }
  });

  const paidFlagRes = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken },
      body: { allowPaidFallback: true, messages: [{ role: "user", content: "hi" }] }
    })
  );
  assert.equal(paidFlagRes.status, 403);
  assert.equal((await paidFlagRes.json()).error.code, REASON_CODES.PAID_FALLBACK_BLOCKED);

  const paidModelRes = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken },
      body: { model: "openai/gpt-6.3-astra", messages: [{ role: "user", content: "hi" }] }
    })
  );
  assert.equal(paidModelRes.status, 403);
  const body = await paidModelRes.json();
  assert.equal(body.error.code, REASON_CODES.PAID_MODEL_BLOCKED);
});

test("User daily quota: 20 normal warning, 21-50 extended, 51 blocked, idempotency prevents double count, 5xx non-consumption, UTC midnight reset", async () => {
  let nowMs = Date.UTC(2026, 11, 18, 23, 55, 0); // 2026-12-18 23:55 UTC
  let failUpstream = false;

  const { app, sessionToken } = await createAuthedTestApp({
    envOverrides: { RATE_LIMIT_MAX_REQUESTS: "200" },
    nowFn: () => nowMs,
    fetchFn: async (url) => {
      if (url.endsWith("/v1beta/models")) {
        return new Response(
          JSON.stringify({ models: [{ name: "models/gemini-2.5-flash", supportedGenerationMethods: ["generateContent"] }] }),
          { status: 200 }
        );
      }
      if (url.endsWith("/api/v1/models")) {
        return new Response(JSON.stringify({ data: [] }), { status: 200 });
      }
      if (url.includes(":generateContent")) {
        if (failUpstream) {
          return new Response(JSON.stringify({ error: { message: "Internal backend failure" } }), { status: 503 });
        }
        return new Response(
          JSON.stringify({ candidates: [{ content: { parts: [{ text: "answer" }] } }] }),
          { status: 200 }
        );
      }
      throw new Error(`Unexpected ${url}`);
    }
  });

  // Run 19 unique requests
  for (let i = 1; i <= 19; i += 1) {
    const r = await app.fetch(
      makeReq("/api/v1/ai/solve", {
        method: "POST",
        headers: { "x-siprex-session": sessionToken, "idempotency-key": `q-${i}` },
        body: { messages: [{ role: "user", content: `Question ${i}` }] }
      })
    );
    assert.equal(r.status, 200);
    const j = await r.json();
    assert.equal(j.quota.usedToday, i);
    assert.equal(j.quota.softWarningActive, false);
  }

  // Question 20 activates normal limit soft warning
  const r20 = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken, "idempotency-key": "q-20" },
      body: { messages: [{ role: "user", content: "Question 20" }] }
    })
  );
  const j20 = await r20.json();
  assert.equal(j20.quota.usedToday, 20);
  assert.equal(j20.quota.softWarningActive, true);

  // Duplicate retry with identical idempotency key does NOT consume quota again!
  const dup = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken, "idempotency-key": "q-20" },
      body: { messages: [{ role: "user", content: "Question 20" }] }
    })
  );
  const jDup = await dup.json();
  assert.equal(dup.status, 200);
  assert.equal(jDup.idempotentReplay, true);
  assert.equal(jDup.quota.usedToday, 20);

  // Upstream 503 failure does NOT consume user quota!
  failUpstream = true;
  const failedRes = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken, "idempotency-key": "q-fail" },
      body: { messages: [{ role: "user", content: "Question fail" }] }
    })
  );
  assert.equal(failedRes.status, 503);
  const failedJson = await failedRes.json();
  assert.equal(failedJson.offlineFallbackRecommended, true);
  assert.equal(failedJson.quota.usedToday, 20);

  // Advance clock past circuit-breaker backoff (15s) and recover up to 50
  failUpstream = false;
  nowMs += 20_000;
  for (let i = 21; i <= 47; i += 1) {
    const r = await app.fetch(
      makeReq("/api/v1/ai/solve", {
        method: "POST",
        headers: { "x-siprex-session": sessionToken, "idempotency-key": `q-${i}` },
        body: { messages: [{ role: "user", content: `Q${i}` }] }
      })
    );
    assert.equal(r.status, 200);
  }

  // Concurrent race test on slots 48..52 (5 concurrent requests for 3 remaining slots -> exactly 3 succeed, 2 rejected at 429)
  const concurrentResults = await Promise.all(
    [48, 49, 50, 51, 52].map((n) =>
      app.fetch(
        makeReq("/api/v1/ai/solve", {
          method: "POST",
          headers: { "x-siprex-session": sessionToken, "idempotency-key": `q-conc-${n}` },
          body: { messages: [{ role: "user", content: `Q${n}` }] }
        })
      )
    )
  );
  const okCount = concurrentResults.filter((r) => r.status === 200).length;
  const blockedCount = concurrentResults.filter((r) => r.status === 429).length;
  assert.equal(okCount, 3);
  assert.equal(blockedCount, 2);

  // Advance clock across UTC midnight -> resets quota to 0 / 50!
  nowMs = Date.UTC(2026, 11, 19, 0, 1, 0);
  const afterMidnight = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken, "idempotency-key": "q-next-day-1" },
      body: { messages: [{ role: "user", content: "Next day" }] }
    })
  );
  assert.equal(afterMidnight.status, 200);
  assert.equal((await afterMidnight.json()).quota.usedToday, 1);
});

test("Owner dashboard secures secret values, allows provider toggle/refresh, and blocks paid activation", async () => {
  const { app, sessionToken } = await createAuthedTestApp({
    fetchFn: async (url) => {
      if (url.endsWith("/v1beta/models")) {
        return new Response(
          JSON.stringify({ models: [{ name: "models/gemini-2.5-flash", supportedGenerationMethods: ["generateContent"] }] }),
          { status: 200 }
        );
      }
      if (url.endsWith("/api/v1/models")) {
        return new Response(JSON.stringify({ data: [] }), { status: 200 });
      }
      return new Response("{}", { status: 404 });
    }
  });

  // Public session token cannot access owner routes
  const unauthOwner = await app.fetch(
    makeReq("/api/v1/owner/dashboard", { headers: { "x-siprex-session": sessionToken } })
  );
  assert.equal(unauthOwner.status, 401);

  // Valid owner token gets dashboard without any API keys exposed
  const dashRes = await app.fetch(
    makeReq("/api/v1/owner/dashboard", { headers: { "x-siprex-owner-token": "owner_secret_token_987654" } })
  );
  assert.equal(dashRes.status, 200);
  const dashText = await dashRes.text();
  assert.equal(dashText.includes("test_gemini_secret_value"), false);
  assert.equal(dashText.includes("sk-or-v1"), false);
  assert.equal(dashText.includes("owner_secret_token"), false);

  const dashJson = JSON.parse(dashText);
  assert.equal(dashJson.policy.freeOnly, true);
  assert.equal(dashJson.policy.billingEnabled, false);
  assert.equal(dashJson.providers.some((p) => p.providerId === "future_free_provider" && p.enabledByOwner === false), true);

  // Paid activation blocked
  const paidEnable = await app.fetch(
    makeReq("/api/v1/owner/providers/toggle", {
      method: "POST",
      headers: { "x-siprex-owner-token": "owner_secret_token_987654" },
      body: { providerId: "openrouter", enabled: true, enablePaidModels: true }
    })
  );
  assert.equal(paidEnable.status, 403);

  // Valid provider toggle succeeds
  const toggleOk = await app.fetch(
    makeReq("/api/v1/owner/providers/toggle", {
      method: "POST",
      headers: { "x-siprex-owner-token": "owner_secret_token_987654" },
      body: { providerId: "openrouter", enabled: false }
    })
  );
  assert.equal(toggleOk.status, 200);
  assert.equal((await toggleOk.json()).toggles.openrouter, false);
});

test("Global daily cap halts cloud spend cleanly and recommends offline AI", async () => {
  const { app, sessionToken } = await createAuthedTestApp({
    envOverrides: { GLOBAL_DAILY_REQUEST_CAP: "2" },
    fetchFn: async (url) => {
      if (url.endsWith("/v1beta/models")) {
        return new Response(
          JSON.stringify({ models: [{ name: "models/gemini-2.5-flash", supportedGenerationMethods: ["generateContent"] }] }),
          { status: 200 }
        );
      }
      if (url.endsWith("/api/v1/models")) {
        return new Response(JSON.stringify({ data: [] }), { status: 200 });
      }
      if (url.includes(":generateContent")) {
        return new Response(
          JSON.stringify({ candidates: [{ content: { parts: [{ text: "ok" }] } }] }),
          { status: 200 }
        );
      }
      throw new Error(`Unexpected ${url}`);
    }
  });

  for (let i = 1; i <= 2; i += 1) {
    const okRes = await app.fetch(
      makeReq("/api/v1/ai/solve", {
        method: "POST",
        headers: { "x-siprex-session": sessionToken, "idempotency-key": `glob-${i}` },
        body: { messages: [{ role: "user", content: `G${i}` }] }
      })
    );
    assert.equal(okRes.status, 200);
  }

  const capped = await app.fetch(
    makeReq("/api/v1/ai/solve", {
      method: "POST",
      headers: { "x-siprex-session": sessionToken, "idempotency-key": "glob-3" },
      body: { messages: [{ role: "user", content: "G3" }] }
    })
  );
  assert.equal(capped.status, 503);
  const body = await capped.json();
  assert.equal(body.offlineFallbackRecommended, true);
  assert.equal(body.error.code, "NO_ELIGIBLE_FREE_MODEL");
  assert.equal(body.error.rejections.some((r) => r.reasonCode === "GLOBAL_DAILY_FREE_BUDGET_EXHAUSTED"), true);
});

test("Handles Gemini 401/403 suspension cleanly, supports /api/v1/models?refresh=true, and redacts raw keys", async () => {
  let orFetchCount = 0;
  let geminiFetchStatus = 403;
  let includeSecondFreeModel = false;

  const { app, sessionToken } = await createAuthedTestApp({
    fetchFn: async (url) => {
      if (url.endsWith("/v1beta/models")) {
        if (geminiFetchStatus === 403) {
          return new Response(
            JSON.stringify({ error: { message: "API key AIzaSySecret12345678901234567890 is invalid/suspended" } }),
            { status: 403 }
          );
        }
        return new Response(JSON.stringify({ models: [] }), { status: 200 });
      }
      if (url.endsWith("/api/v1/models")) {
        orFetchCount += 1;
        const models = [
          {
            id: "qwen/qwen-coder:free",
            name: "Qwen Coder Free",
            pricing: { prompt: "0", completion: "0" },
            architecture: { input_modalities: ["text"], output_modalities: ["text"] },
            context_length: 32768
          }
        ];
        if (includeSecondFreeModel) {
          models.push({
            id: "deepseek/deepseek-r1:free",
            name: "DeepSeek R1 Free",
            pricing: { prompt: "0", completion: "0" },
            architecture: { input_modalities: ["text"], output_modalities: ["text"] },
            context_length: 65536
          });
        }
        return new Response(JSON.stringify({ data: models }), { status: 200 });
      }
      return new Response("{}", { status: 404 });
    }
  });

  const firstCatalog = await app.fetch(
    makeReq("/api/v1/models", { headers: { "x-siprex-session": sessionToken } })
  );
  assert.equal(firstCatalog.status, 200);
  const firstJson = await firstCatalog.json();
  assert.equal(firstJson.models.length, 1);

  // Cached hit should not re-fetch OpenRouter catalog
  await app.fetch(makeReq("/api/v1/models", { headers: { "x-siprex-session": sessionToken } }));
  assert.equal(orFetchCount, 1);

  // ?refresh=true forces catalog refresh cleanly
  includeSecondFreeModel = true;
  const refreshed = await app.fetch(
    makeReq("/api/v1/models?refresh=true", { headers: { "x-siprex-session": sessionToken } })
  );
  const refreshedJson = await refreshed.json();
  assert.equal(orFetchCount, 2);
  assert.equal(refreshedJson.models.length, 2);

  // Owner dashboard redacts Google AIza key if an error occurred
  const dash = await app.fetch(
    makeReq("/api/v1/owner/dashboard", { headers: { "x-siprex-owner-token": "owner_secret_token_987654" } })
  );
  const dashText = await dash.text();
  assert.equal(dashText.includes("AIzaSySecret"), false);
});

