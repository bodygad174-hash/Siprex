import http from "node:http";
import { loadConfig } from "./config.mjs";
import { SlidingWindowLimiter } from "./rateLimiter.mjs";
import { handleProxyRequest } from "./openrouterProxy.mjs";

export function createProxyServer(customConfig = null) {
  const config = customConfig || loadConfig(process.env);
  const limiter = new SlidingWindowLimiter({
    maxRequests: config.rateLimitMaxRequests,
    windowMs: config.rateLimitWindowMs,
    maxDailyCostUsd: config.maxDailyEstimatedCostUsd
  });

  return http.createServer(async (req, res) => {
    if (req.method === "GET" && (req.url === "/health" || req.url === "/healthz")) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, service: "siprex-openrouter-proxy" }));
      return;
    }

    if (req.method !== "POST" || (req.url !== "/api/v1/chat/completions" && req.url !== "/")) {
      res.writeHead(404, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ error: { code: "NOT_FOUND", message: "Route not found" } }));
      return;
    }

    let raw = "";
    let size = 0;
    let aborted = false;

    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > config.maxBodyBytes) {
        aborted = true;
        res.writeHead(413, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ error: { code: "PAYLOAD_TOO_LARGE", message: "Body size limit exceeded" } }));
        req.destroy();
        return;
      }
      raw += chunk.toString("utf8");
    });

    req.on("end", async () => {
      if (aborted) return;
      let body = null;
      try {
        body = raw ? JSON.parse(raw) : null;
      } catch {
        res.writeHead(400, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ error: { code: "INVALID_JSON", message: "Malformed JSON body" } }));
        return;
      }

      const forwardedFor = req.headers["x-forwarded-for"];
      const remoteIp = Array.isArray(forwardedFor)
        ? forwardedFor[0]
        : typeof forwardedFor === "string"
          ? forwardedFor.split(",")[0].trim()
          : req.socket?.remoteAddress || "unknown";

      const result = await handleProxyRequest({
        headers: req.headers,
        body,
        remoteAddress: remoteIp,
        config,
        limiter
      });

      res.writeHead(result.statusCode, result.headers);
      res.end(JSON.stringify(result.body));
    });
  });
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const config = loadConfig(process.env);
  const server = createProxyServer(config);
  server.listen(config.port, () => {
    console.log(`Siprex OpenRouter proxy listening on port ${config.port}`);
  });
}
