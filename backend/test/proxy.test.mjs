import test from "node:test";
import assert from "node:assert/strict";
import { loadConfig } from "../src/config.mjs";
import { SlidingWindowLimiter } from "../src/rateLimiter.mjs";
import { handleProxyRequest } from "../src/openrouterProxy.mjs";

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
