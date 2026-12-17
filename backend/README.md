# Siprex Secure OpenRouter Backend Proxy

This backend keeps `OPENROUTER_API_KEY` completely off the Android APK and out of source control.

## Required Manual Setup (Do NOT share keys in chat)
1. Deploy either:
   - **Cloud Run** (`gcloud run deploy siprex-openrouter-proxy --source ./backend --set-secrets OPENROUTER_API_KEY=OPENROUTER_API_KEY:latest`), OR
   - **Firebase Cloud Functions v2** wrapping `siprexOpenRouterHandler` from `backend/index.js` with `secrets: ["OPENROUTER_API_KEY"]`.
2. Store your `OPENROUTER_API_KEY` in **Google Cloud Secret Manager** (never in `.env` or APK code).
3. Copy the deployed HTTPS endpoint (for example `https://siprex-openrouter-proxy-xxxxx.run.app/api/v1/chat/completions`) into **AI Studio Secrets** (or local `.env` not committed to Git) as:
   ```
   OPENROUTER_PROXY_URL=https://your-deployed-proxy-url/api/v1/chat/completions
   ```
4. Re-build the Android app so `BuildConfig.OPENROUTER_PROXY_URL` points to your secure backend.
