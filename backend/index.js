import { loadConfig } from "./src/config.mjs";
import { SlidingWindowLimiter } from "./src/rateLimiter.mjs";
import { handleProxyRequest } from "./src/openrouterProxy.mjs";

const sharedLimiterMap = new WeakMap();

function getLimiterForConfig(config) {
  let limiter = sharedLimiterMap.get(config);
  if (!limiter) {
    limiter = new SlidingWindowLimiter({
      maxRequests: config.rateLimitMaxRequests,
      windowMs: config.rateLimitWindowMs,
      maxDailyCostUsd: config.maxDailyEstimatedCostUsd
    });
    sharedLimiterMap.set(config, limiter);
  }
  return limiter;
}

/**
 * Cloud Functions v2 / HTTP handler export:
 *   import { onRequest } from "firebase-functions/v2/https";
 *   export const openrouterProxy = onRequest({ secrets: ["OPENROUTER_API_KEY"] }, siprexOpenRouterHandler);
 */
export async function siprexOpenRouterHandler(req, res) {
  if (req.method === "GET") {
    res.status(200).json({ ok: true, service: "siprex-openrouter-proxy" });
    return;
  }
  if (req.method !== "POST") {
    res.status(405).json({ error: { code: "METHOD_NOT_ALLOWED", message: "Only POST is supported" } });
    return;
  }

  const config = loadConfig(process.env);
  const limiter = getLimiterForConfig(config);
  const remoteIp =
    (typeof req.headers["x-forwarded-for"] === "string" && req.headers["x-forwarded-for"].split(",")[0].trim()) ||
    req.ip ||
    "unknown";

  const result = await handleProxyRequest({
    headers: req.headers,
    body: req.body,
    remoteAddress: remoteIp,
    config,
    limiter
  });

  for (const [k, v] of Object.entries(result.headers)) {
    res.setHeader(k, v);
  }
  res.status(result.statusCode).json(result.body);
}
