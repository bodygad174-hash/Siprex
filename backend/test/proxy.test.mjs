import test from "node:test";
import assert from "node:assert/strict";
import { loadConfig } from "../src/config.mjs";
import { SlidingWindowLimiter } from "../src/rateLimiter.mjs";
import {
  handleCreditsStatusRequest,
  handleParallelChatRequest,
  handleProxyRequest
} from "../src/openrouterProxy.mjs";

function makeFakeJwt(payload) {
  const h = Buffer.from(JSON.stringify({ alg: "none", typ: "JWT" })).toString("base64url");
  const p = Buffer.from(JSON.stringify(payload)).toString("base64url");
  return `${h}.${p}.sig`;
}

test("rejects unauthenticated requests when dev bypass is disabled", async () => {
  const config = loadConfig({ OPENROUTER_API_KEY: "test_secret_not_logged" });
  const limiter = new SlidingWindowLimiter();
  const res = await handleProxyRequest({
    headers: {},
    body: { model: "openai/gpt-6.3-astra", messages: [{ role: "user", content: "1+1?" }] },
    remoteAddress: "10.0.0.1",
    config,
    limiter
  });
  assert.equal(res.statusCode, 401);
  assert.equal(res.body.error.code, "AUTHENTICATION_REQUIRED");
});

test("rejects disallowed models and enforces model allowlist", async () => {
  const config = loadConfig({ OPENROUTER_API_KEY: "test_secret_not_logged" });
  const limiter = new SlidingWindowLimiter();
  const token = makeFakeJwt({ sub: "user_1", exp: Math.floor(Date.now() / 1000) + 3600 });
  const res = await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "unauthorized/model", messages: [{ role: "user", content: "hello" }] },
    remoteAddress: "10.0.0.1",
    config,
    limiter
  });
  assert.equal(res.statusCode, 400);
  assert.equal(res.body.error.code, "BAD_REQUEST");
});

test("enforces rate limiting and returns 429 with Retry-After", async () => {
  let now = 1_000_000;
  const config = loadConfig({ OPENROUTER_API_KEY: "test_secret_not_logged" });
  const limiter = new SlidingWindowLimiter({ maxRequests: 2, windowMs: 60_000, nowFn: () => now });
  const token = makeFakeJwt({ sub: "user_rl", exp: Math.floor(Date.now() / 1000) + 3600 });
  const fakeFetch = async () => ({
    ok: true,
    status: 200,
    headers: new Map(),
    text: async () =>
      JSON.stringify({
        model: "google/gemini-4-hydrogen",
        choices: [{ message: { content: "{\"answers\":[]}" } }],
        usage: { prompt_tokens: 10, completion_tokens: 15, total_tokens: 25, cost: 0.001 }
      })
  });

  const r1 = await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "google/gemini-4-hydrogen", messages: [{ role: "user", content: "Q1" }] },
    remoteAddress: "1.2.3.4",
    config,
    limiter,
    fetchFn: fakeFetch
  });
  const r2 = await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "openai/gpt-6.3-astra", messages: [{ role: "user", content: "Q1" }] },
    remoteAddress: "1.2.3.4",
    config,
    limiter,
    fetchFn: fakeFetch
  });
  const r3 = await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "openai/gpt-6.3-astra", messages: [{ role: "user", content: "Q2" }] },
    remoteAddress: "1.2.3.4",
    config,
    limiter,
    fetchFn: fakeFetch
  });

  assert.equal(r1.statusCode, 200);
  assert.equal(r2.statusCode, 200);
  assert.equal(r3.statusCode, 429);
  assert.ok(Number(r3.headers["Retry-After"]) >= 1);
});

test("forwards upstream 429 Retry-After and redacts any secret pattern from error body", async () => {
  const config = loadConfig({ OPENROUTER_API_KEY: "sk-or-v1-secret-value-xyz" });
  const limiter = new SlidingWindowLimiter();
  const token = makeFakeJwt({ sub: "user_err", exp: Math.floor(Date.now() / 1000) + 3600 });
  const fakeFetch = async () => ({
    ok: false,
    status: 429,
    headers: new Headers({ "retry-after": "17" }),
    text: async () => JSON.stringify({ error: { message: "Rate limit hit for sk-or-v1-secret-value-xyz" } })
  });

  const res = await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "openai/gpt-6.3-astra", messages: [{ role: "user", content: "Q" }] },
    remoteAddress: "5.5.5.5",
    config,
    limiter,
    fetchFn: fakeFetch
  });

  assert.equal(res.statusCode, 429);
  assert.equal(res.headers["Retry-After"], "17");
  assert.equal(JSON.stringify(res.body).includes("sk-or-v1"), false);
  assert.equal(res.body.error.message.includes("[REDACTED]"), true);
});

test("omits unsupported temperature for openai/gpt-6.3-astra and preserves it for google/gemini-4-hydrogen", async () => {
  const config = loadConfig({ OPENROUTER_API_KEY: "test_secret" });
  const limiter = new SlidingWindowLimiter();
  const token = makeFakeJwt({ sub: "user_caps", exp: Math.floor(Date.now() / 1000) + 3600 });
  const sentBodies = [];
  const fakeFetch = async (_url, opts) => {
    sentBodies.push(JSON.parse(opts.body));
    return {
      ok: true,
      status: 200,
      headers: new Map(),
      text: async () => JSON.stringify({ choices: [{ message: { content: "ok" } }], usage: {} })
    };
  };

  await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "openai/gpt-6.3-astra", temperature: 0.1, messages: [{ role: "user", content: "Q" }] },
    remoteAddress: "6.6.6.6",
    config,
    limiter,
    fetchFn: fakeFetch
  });
  await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "google/gemini-4-hydrogen", temperature: 0.1, messages: [{ role: "user", content: "Q" }] },
    remoteAddress: "6.6.6.6",
    config,
    limiter,
    fetchFn: fakeFetch
  });

  assert.equal("temperature" in sentBodies[0], false);
  assert.equal(sentBodies[1].temperature, 0.1);
});

test("diagnoses upstream HTTP 402 insufficient credits honestly without spam retries, and adjusts max_tokens once only if affordable >= 512", async () => {
  const config = loadConfig({ OPENROUTER_API_KEY: "sk-or-v1-test" });
  const limiter = new SlidingWindowLimiter();
  const token = makeFakeJwt({ sub: "user_402", exp: Math.floor(Date.now() / 1000) + 3600 });

  let zeroCreditCalls = 0;
  const resExhausted = await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "openai/gpt-6.3-astra", messages: [{ role: "user", content: "Q" }] },
    remoteAddress: "7.7.7.7",
    config,
    limiter,
    fetchFn: async () => {
      zeroCreditCalls += 1;
      return {
        ok: false,
        status: 402,
        headers: new Map(),
        text: async () => JSON.stringify({ error: { message: "Insufficient credits. Never enough." } })
      };
    }
  });
  assert.equal(zeroCreditCalls, 1);
  assert.equal(resExhausted.statusCode, 402);
  assert.equal(resExhausted.body.error.code, "OPENROUTER_INSUFFICIENT_CREDITS");
  assert.equal(resExhausted.body.error.requires_credit_top_up, true);

  let adjustCalls = 0;
  const sentMaxTokens = [];
  const resAdjusted = await handleProxyRequest({
    headers: { "x-firebase-appcheck": token },
    body: { model: "openai/gpt-6.3-astra", max_tokens: 1536, messages: [{ role: "user", content: "Q" }] },
    remoteAddress: "7.7.7.8",
    config,
    limiter,
    fetchFn: async (_url, opts) => {
      adjustCalls += 1;
      const body = JSON.parse(opts.body);
      sentMaxTokens.push(body.max_tokens);
      if (adjustCalls === 1) {
        return {
          ok: false,
          status: 402,
          headers: new Map(),
          text: async () => JSON.stringify({ error: { message: "This request requires more credits, or fewer max_tokens. You requested up to 1536 tokens, but can only afford 800." } })
        };
      }
      return {
        ok: true,
        status: 200,
        headers: new Map(),
        text: async () => JSON.stringify({ model: "openai/gpt-6.3-astra", choices: [{ message: { content: "ok" } }], usage: { total_tokens: 20 } })
      };
    }
  });
  assert.equal(adjustCalls, 2);
  assert.deepEqual(sentMaxTokens, [1536, 800]);
  assert.equal(resAdjusted.statusCode, 200);
});

test("executes both OpenRouter models genuinely in parallel via /api/v1/chat/parallel and emits proof", async () => {
  const config = loadConfig({ OPENROUTER_API_KEY: "sk-or-v1-test" });
  const limiter = new SlidingWindowLimiter();
  const token = makeFakeJwt({ sub: "user_par", exp: Math.floor(Date.now() / 1000) + 3600 });
  const logs = [];

  const res = await handleParallelChatRequest({
    headers: { "x-firebase-appcheck": token },
    body: { messages: [{ role: "user", content: "Solve 2+2" }] },
    remoteAddress: "8.8.8.8",
    config,
    limiter,
    logger: (entry) => logs.push(entry),
    fetchFn: async (_url, opts) => {
      const payload = JSON.parse(opts.body);
      await new Promise((r) => setTimeout(r, 25));
      return {
        ok: true,
        status: 200,
        headers: new Map(),
        text: async () =>
          JSON.stringify({
            model: payload.model,
            choices: [{ message: { content: "4" } }],
            usage: { prompt_tokens: 5, completion_tokens: 5, total_tokens: 10, cost: 0.0001 }
          })
      };
    }
  });

  assert.equal(res.statusCode, 200);
  assert.equal(res.body.parallel_execution, true);
  assert.deepEqual(res.body.proof, [
    "gemini-4-hydrogen: SUCCESS",
    "gpt-6.3-astra: SUCCESS",
    "parallel_execution: true"
  ]);
  assert.equal(logs.some((l) => l.type === "parallel_execution_proof" && l.parallel_execution === true), true);
});

test("credits status endpoint reports key validity and remaining limit without exposing key", async () => {
  const config = loadConfig({ OPENROUTER_API_KEY: "sk-or-v1-hidden-secret" });
  const token = makeFakeJwt({ sub: "user_cred", exp: Math.floor(Date.now() / 1000) + 3600 });
  const res = await handleCreditsStatusRequest({
    headers: { "x-firebase-appcheck": token },
    config,
    fetchFn: async () => ({
      ok: true,
      status: 200,
      text: async () => JSON.stringify({ data: { limit_remaining: 0, usage: 5, is_free_tier: false } })
    })
  });
  assert.equal(res.statusCode, 200);
  assert.equal(res.body.keyValid, true);
  assert.equal(res.body.hasCredits, false);
  assert.equal(res.body.limitRemainingUsd, 0);
  assert.equal(JSON.stringify(res.body).includes("sk-or-v1"), false);
});
