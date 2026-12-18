const textEncoder = new TextEncoder();

export function constantTimeEquals(a, b) {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function bytesToBase64Url(bytes) {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function base64UrlToBytes(str) {
  const padded = str.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (str.length % 4)) % 4);
  const bin = atob(padded);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
  return out;
}

export async function sha256Hex(input) {
  const digest = await crypto.subtle.digest("SHA-256", textEncoder.encode(String(input || "")));
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

async function signHmac(secret, data) {
  const key = await crypto.subtle.importKey(
    "raw",
    textEncoder.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, textEncoder.encode(data));
  return bytesToBase64Url(new Uint8Array(sig));
}

async function verifyHmac(secret, data, sigB64) {
  const key = await crypto.subtle.importKey(
    "raw",
    textEncoder.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["verify"]
  );
  const sigBytes = base64UrlToBytes(sigB64);
  return crypto.subtle.verify("HMAC", key, sigBytes, textEncoder.encode(data));
}

export async function issueDeviceSessionToken({ deviceId, appInstallHash, config, nowMs = Date.now() }) {
  const cleanDevice = String(deviceId || "").trim().slice(0, 128);
  if (!cleanDevice || cleanDevice.length < 8) {
    return { ok: false, statusCode: 400, code: "INVALID_DEVICE_ID", message: "Valid deviceId required" };
  }
  const secret = config.sessionSigningSecret;
  if (!secret) {
    return {
      ok: false,
      statusCode: 503,
      code: "SESSION_SIGNING_NOT_CONFIGURED",
      message: "SIPREX_SESSION_SIGNING_SECRET is not configured on backend"
    };
  }

  const userKey = `dev:${(await sha256Hex(`${cleanDevice}:${appInstallHash || ""}`)).slice(0, 24)}`;
  const payloadObj = {
    sub: userKey,
    iat: Math.floor(nowMs / 1000),
    exp: Math.floor(nowMs / 1000) + 7 * 24 * 3600
  };
  const payloadB64 = bytesToBase64Url(textEncoder.encode(JSON.stringify(payloadObj)));
  const sig = await signHmac(secret, payloadB64);
  return {
    ok: true,
    token: `${payloadB64}.${sig}`,
    userKey,
    expiresAtEpochSeconds: payloadObj.exp
  };
}

function decodeJwtPayloadUnsafe(token) {
  const parts = String(token || "").split(".");
  if (parts.length !== 3) return null;
  try {
    const bytes = base64UrlToBytes(parts[1]);
    return JSON.parse(new TextDecoder().decode(bytes));
  } catch {
    return null;
  }
}

export async function verifyClientRequest(headersObj, config, nowMs = Date.now()) {
  const headers = {};
  for (const [k, v] of Object.entries(headersObj || {})) {
    headers[k.toLowerCase()] = Array.isArray(v) ? v[0] : String(v || "");
  }

  const sessionToken = (headers["x-siprex-session"] || "").trim();
  const proxyToken = (headers["x-siprex-proxy-token"] || "").trim();
  const appCheckToken = (headers["x-firebase-appcheck"] || "").trim();
  const authHeader = (headers["authorization"] || "").trim();
  const deviceHeader = (headers["x-siprex-device-id"] || "").trim();
  const bearer = authHeader.toLowerCase().startsWith("bearer ") ? authHeader.slice(7).trim() : "";

  // Block any attempt by client to transmit raw upstream API keys
  if (
    bearer.startsWith("sk-or-") ||
    proxyToken.startsWith("sk-or-") ||
    bearer.startsWith("AIza") ||
    headers["x-goog-api-key"]
  ) {
    return { ok: false, statusCode: 400, code: "CLIENT_SECRET_FORBIDDEN" };
  }

  if (sessionToken && config.sessionSigningSecret) {
    const parts = sessionToken.split(".");
    if (parts.length === 2) {
      const valid = await verifyHmac(config.sessionSigningSecret, parts[0], parts[1]).catch(() => false);
      if (valid) {
        try {
          const payload = JSON.parse(new TextDecoder().decode(base64UrlToBytes(parts[0])));
          if (payload.sub && (!payload.exp || payload.exp > Math.floor(nowMs / 1000) - 60)) {
            return { ok: true, userKey: String(payload.sub), authType: "signed_session" };
          }
        } catch {
          // fall through
        }
      }
    }
    return { ok: false, statusCode: 401, code: "INVALID_SESSION_TOKEN" };
  }

  if (config.proxyAuthToken && proxyToken) {
    if (constantTimeEquals(proxyToken, config.proxyAuthToken)) {
      const devSuffix = deviceHeader ? (await sha256Hex(deviceHeader)).slice(0, 16) : "token";
      return { ok: true, userKey: `proxy:${devSuffix}`, authType: "proxy_token" };
    }
    return { ok: false, statusCode: 401, code: "INVALID_PROXY_TOKEN" };
  }

  if (appCheckToken) {
    const payload = decodeJwtPayloadUnsafe(appCheckToken);
    if (payload && (!payload.exp || payload.exp > Math.floor(nowMs / 1000) - 60)) {
      const sub = String(payload.sub || "appcheck").slice(0, 32);
      const devPart = deviceHeader ? (await sha256Hex(deviceHeader)).slice(0, 12) : "nodev";
      return { ok: true, userKey: `ac:${sub}:${devPart}`, authType: "appcheck" };
    }
    return { ok: false, statusCode: 401, code: "INVALID_APPCHECK_TOKEN" };
  }

  if (config.allowUnauthenticatedDev) {
    const devPart = deviceHeader ? (await sha256Hex(deviceHeader)).slice(0, 16) : "local";
    return { ok: true, userKey: `dev:${devPart}`, authType: "dev_bypass" };
  }

  return { ok: false, statusCode: 401, code: "AUTHENTICATION_REQUIRED" };
}

export function verifyOwnerAdminRequest(headersObj, config) {
  if (!config.ownerAdminToken) {
    return { ok: false, statusCode: 503, code: "OWNER_AUTH_NOT_CONFIGURED", message: "OWNER_ADMIN_TOKEN not set" };
  }
  const headers = {};
  for (const [k, v] of Object.entries(headersObj || {})) {
    headers[k.toLowerCase()] = Array.isArray(v) ? v[0] : String(v || "");
  }
  const supplied = (headers["x-siprex-owner-token"] || "").trim();
  if (!supplied || !constantTimeEquals(supplied, config.ownerAdminToken)) {
    return { ok: false, statusCode: 401, code: "OWNER_UNAUTHORIZED", message: "Valid owner admin token required" };
  }
  return { ok: true };
}
