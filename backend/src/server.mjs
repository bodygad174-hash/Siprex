import http from "node:http";
import { InMemoryStorageAdapter } from "./storageAdapter.mjs";
import { createSiprexWorkerApp } from "./workerApp.mjs";

export function createProxyServer(customEnv = null) {
  const storage = new InMemoryStorageAdapter();
  const app = createSiprexWorkerApp({
    env: customEnv || process.env,
    storage
  });

  return http.createServer(async (req, res) => {
    try {
      const chunks = [];
      for await (const chunk of req) {
        chunks.push(chunk);
      }
      const rawBody = Buffer.concat(chunks);
      const origin = `http://${req.headers.host || "127.0.0.1"}`;
      const webReq = new Request(`${origin}${req.url || "/"}`, {
        method: req.method,
        headers: req.headers,
        body: req.method === "GET" || req.method === "HEAD" ? undefined : rawBody
      });

      const webRes = await app.fetch(webReq);
      const resHeaders = {};
      webRes.headers.forEach((v, k) => {
        resHeaders[k] = v;
      });
      res.writeHead(webRes.status, resHeaders);
      res.end(await webRes.text());
    } catch (err) {
      res.writeHead(500, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: { code: "SERVER_ERROR", message: err?.message || "Server error" } }));
    }
  });
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const port = Number.parseInt(process.env.PORT || "8080", 10) || 8080;
  const server = createProxyServer(process.env);
  server.listen(port, () => {
    console.log(`Siprex Zero-Cost AI server listening on port ${port}`);
  });
}
