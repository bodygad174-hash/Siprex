# SIPREX Complete Public Zero-Cost AI Platform — Beginner Setup & Deployment Guide

This guide explains step by step how an owner with **zero paid accounts or billing cards** can deploy and run the complete Siprex zero-cost platform for public users on Android.

---

## Section A — Zero-Cost Architecture Overview
1. **Cloudflare Workers Free ($0/month):** Runs `/backend/src/worker.mjs` as the secure backend API gateway (100,000 requests/day free, 10 ms CPU/invocation).
2. **Cloudflare Durable Objects SQLite Free ($0/month):** Runs `SiprexLedgerDO` inside the same Worker for atomic, zero-race daily user quotas (20 normal / 50 max per UTC day), idempotency keys, catalog caching, and global protection.
3. **Google Gemini Developer API (Free Tier, No Billing Card):** Direct free tier models (`gemini-2.5-flash`, `gemini-2.5-flash-lite`) via `/v1beta/models` + `:generateContent`.
4. **OpenRouter Free Dynamic Catalog ($0/month):** Dynamically queries `GET /api/v1/models` and strictly accepts only models with verified `"0"` pricing (`prompt="0"`, `completion="0"`, etc., including verified `openrouter/free`).
5. **Android Offline AI (Bundled On-Device GGUF / llama.cpp v1.2.0):** Ships `Qwen3-0.6B-UD-IQ3_XXS` (`282,088,128` B, Apache-2.0, SHA-256 verified) uncompressed inside `assets/models/` with native `arm64-v8a` `libsiprex_llama.so` (MIT). Zero separate model download required by users.
6. **Zero-Cost Lock:** `FREE_ONLY=true`, `PAID_FALLBACK_ALLOWED=false`, `BILLING_ENABLED=false`. No paid model, billing upgrade, or paid fallback is ever permitted.

---

## Section B — Create a Google AI Studio Free API Key (No Billing Enabled)
1. Sign in to [Google AI Studio](https://aistudio.google.com/) with your Google account.
2. Open **Get API Key** -> **Create API key**.
3. **Important:** Do **NOT** click "Enable Billing" or attach a Google Cloud credit card. Staying on the Free Tier ensures Google never charges you if free limits are exceeded (requests simply return HTTP 429).
4. Copy the generated key (`AIza...`) into a safe temporary note (you will store it ONLY inside Cloudflare Worker Secrets in Section F — never in Android code, GitHub, or `.env.example`).

---

## Section C — Create an OpenRouter Free Account + API Key + Spend Guard
1. Sign up on [OpenRouter](https://openrouter.ai/) with an email or GitHub account (do **NOT** add a credit card or buy credits).
2. Go to **Settings -> Keys** -> **Create Key**.
3. Set the key's **Credit Limit** to **`0`** (`$0.00`) as an extra spend guard.
4. Copy the key (`sk-or-v1-...`). Even if a paid model were somehow requested, Siprex's backend blocks all non-zero models **before** making any network call.

---

## Section D — Create a Free Cloudflare Account
1. Sign up at [dash.cloudflare.com/sign-up](https://dash.cloudflare.com/sign-up) on the **Free** plan (no payment method required for Workers Free + Durable Objects SQLite Free).
2. Install Node.js 20+ and verify Wrangler CLI:
   ```bash
   cd backend
   npm install
   npx wrangler --version
   ```
3. Log in to Cloudflare from your terminal:
   ```bash
   npx wrangler login
   ```

---

## Section E — Configure Durable Objects SQLite & Worker (`wrangler.toml`)
The repository already includes `/backend/wrangler.toml` preconfigured for Free Tier SQLite Durable Objects:
- `main = "src/worker.mjs"`
- `compatibility_date = "2025-10-01"`
- `[[durable_objects.bindings]]` -> `SIPREX_LEDGER` (`SiprexLedgerDO`)
- `[[migrations]]` -> `new_sqlite_classes = ["SiprexLedgerDO"]`
- Zero-cost policy vars already locked:
  - `FREE_ONLY = "true"`
  - `PAID_FALLBACK_ALLOWED = "false"`
  - `BILLING_ENABLED = "false"`
  - `NORMAL_DAILY_QUESTIONS_PER_USER = "20"`
  - `MAX_DAILY_QUESTIONS_PER_USER = "50"`

---

## Section F — Set Backend Secrets Securely (Never in APK or GitHub!)
Run these four commands inside `/backend` (never commit secret values into files):
```bash
cd backend

# 1. Google AI Studio Free Key
npx wrangler secret put GEMINI_API_KEY

# 2. OpenRouter $0 Spend-Limited Key
npx wrangler secret put OPENROUTER_API_KEY

# 3. Random HMAC Secret (32+ chars) for device session tokens (example generator below)
# Generate locally: node -e "console.log(require('crypto').randomBytes(32).toString('hex'))"
npx wrangler secret put SIPREX_SESSION_SIGNING_SECRET

# 4. Owner Admin Token (32+ chars) to unlock the Owner Dashboard inside the app
npx wrangler secret put OWNER_ADMIN_TOKEN
```
*(Optional)* To also verify Firebase App Check tokens strictly on the backend, set `REQUIRE_APP_CHECK = "true"` and `FIREBASE_PROJECT_ID = "<your-project-id>"` in `wrangler.toml`.

---

## Section G — Deploy the Free Backend Worker
From `/backend`:
```bash
npm test
npx wrangler deploy
```
Wrangler outputs your public zero-cost HTTPS URL, for example:
`https://siprex-zero-cost-ai.<your-subdomain>.workers.dev`

Verify `/health`:
```bash
curl https://siprex-zero-cost-ai.<your-subdomain>.workers.dev/health
```
Expected JSON: `{"ok":true,"service":"siprex-zero-cost-worker","freeOnly":true,"paidFallbackAllowed":false,"billingEnabled":false,"policyViolation":false}`.

---

## Section H — Connect the Android App to the Backend
1. **Option 1 (Build-time default for all users):** In AI Studio **Secrets Panel** (or build env), set `OPENROUTER_PROXY_URL` to your Worker URL (`https://siprex-zero-cost-ai.<your-subdomain>.workers.dev`). **Never** put `GEMINI_API_KEY`, `OPENROUTER_API_KEY`, or `OWNER_ADMIN_TOKEN` into `.env`, `BuildConfig`, or Kotlin!
2. **Option 2 (Runtime inside the app):** Open the **AI Status & Quota** tab (`الذكاء والحصة`), paste your Worker URL into **عنوان الخادم الخلفي (Backend URL)**, and tap **حفظ العنوان** -> **تحديث الكتالوج**.

---

## Section I — Configure Firebase App Check (Recommended Abuse Guard)
1. In the Firebase Console, open **App Check** -> register your Android package (`com.aistudio.trainingbubble.arxmpk`) with **Play Integrity** for production release builds.
2. Do **NOT** upgrade Firebase to Blaze if you do not want billing; Siprex's cloud AI routes through your Cloudflare Worker (`GEMINI_API_KEY` / `OPENROUTER_API_KEY`) so no Blaze billing is needed.

---

## Section J — Offline GGUF AI Status & Play Asset Delivery Notes
1. Native `llama.cpp v1.2.0` (`7b923e60af99239b876f33c192b736623ab573cf`) is **already integrated** and compiled for `arm64-v8a` using NDK `27.2.12479018` + CMake `3.31.6` into `lib/arm64-v8a/libsiprex_llama.so`.
2. `Qwen3-0.6B-UD-IQ3_XXS` (`282,088,128` B, SHA-256 `0ed6dab036349ba8198324c70002a15397e8bdeb06748eee5c631f872e1eaf2f`, Apache-2.0) is **already bundled** in `app/src/main/assets/models/` (`noCompress += listOf("gguf")`) and extracted once into app-private `filesDir/offline_models/` (excluded from Android Auto Backup).
3. For Google Play Store distribution, consider moving `assets/models/` into an `install-time` Play Asset Delivery pack (limit 1.5 GB) so the base APK/AAB stays small while keeping offline availability immediately after install without manual downloads.
4. Keep Gemini/OpenRouter free-tier cloud routes as primary for Arabic and complex programming; host evaluation showed `Qwen3-0.6B-UD-IQ3_XXS` is fast and useful for short English CS/code snippets offline, but inaccurate on Arabic factual recall and multi-step reasoning.

---

## Section K — Rotate Compromised API Keys Safely
If any key was ever exposed:
1. Revoke the old key immediately in Google AI Studio or OpenRouter Keys.
2. Create a fresh key with `$0` spend limits.
3. Run `npx wrangler secret put GEMINI_API_KEY` (or `OPENROUTER_API_KEY` / `OWNER_ADMIN_TOKEN`).
4. Changes take effect globally in seconds with **no app update required**.

---

## Section L — Verify Every Flow Before Releasing
1. Run backend test suite: `cd backend && npm test`
2. Run Android Robolectric + unit suite: `./gradlew :app:testDebugUnitTest --offline`
3. Check the Android app:
   - **Tab 1 (`المراقبة`):** Start smart bubble & verify overlay/notification/MediaProjection consent still work.
   - **Tab 2 (`الذكاء والحصة`):** Verify `FREE_ONLY = true`, quota shows `X / 50`, normal `20`, local reset time, and catalog loads verified `$0` models.
   - **Tab 3 (`المحلي GGUF`):** Test device inspection, consent dialog, pause/resume download, and honest execution disclosure.
   - **Tab 4 (`المالك`):** Enter `OWNER_ADMIN_TOKEN` (ephemeral in memory) -> load aggregate stats, verify toggles & catalog timestamps.

---

## Section M — Common Beginner Mistakes & Fixes
- **Mistake 1:** Putting `GEMINI_API_KEY` or `OPENROUTER_API_KEY` in Android `.env` or `BuildConfig`. **Fix:** Delete from Android immediately; store ONLY via `npx wrangler secret put`.
- **Mistake 2:** Attaching a billing card "just in case". **Fix:** Never enable billing; Siprex will hard-block any non-zero model (`PAID_MODEL_BLOCKED`) and fall back to Offline AI instead.
- **Mistake 3:** Expecting a paid OpenRouter model to work by adding `:free`. **Fix:** Siprex parses numeric `pricing.*` fields directly (`=== 0`) and rejects all `null`, missing, `"-1"`, or `> 0` pricing regardless of model name.
- **Mistake 4:** Testing offline download on cellular without consent. **Fix:** Connect Wi-Fi or check the explicit cellular download confirmation box inside the consent dialog.
