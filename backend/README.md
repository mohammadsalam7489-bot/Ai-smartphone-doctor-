# AI Smartphone Doctor — Secure Server-Side AI Proxy

This lightweight proxy keeps your `GEMINI_API_KEY` **100% off Android APKs, GitHub repositories, and client bytecode**.

## Supported Models
Calls Google Gemini `v1beta` `generateContent` using currently supported Gemini 3.x models:
1. `gemini-3.8-flash` (primary)
2. `gemini-3.5-flash-lite` (automatic fallback on 404/429/503)
3. `gemini-3-flash-preview` (secondary fallback)

Retired `gemini-1.5-flash`, `gemini-2.0-flash`, and `gemini-2.5-flash` are completely excluded.

## Option A: Automatic GitHub Actions + Cloudflare Workers (Free, Zero Cold Start)
Add these 3 secrets under GitHub **Settings -> Secrets and variables -> Actions -> Secrets**:
1. `GEMINI_API_KEY` — Your rotated Google AI Studio Gemini key
2. `CLOUDFLARE_API_TOKEN` — Cloudflare token with **Edit Cloudflare Workers** permission
3. `CLOUDFLARE_ACCOUNT_ID` — Your Cloudflare Account ID

On every push to `main`, `.github/workflows/android-auto-release.yml` deploys `backend/cloudflare-worker.js`, encrypts `GEMINI_API_KEY` server-side via `wrangler secret put`, and automatically passes the live `https://*.workers.dev` URL into `AI_PROXY_URL` when building the APK.

## Option B: Free Render Blueprint (No API Token Needed)
1. On Render.com, create a Blueprint / Web Service from this repo using root `render.yaml`.
2. Add `GEMINI_API_KEY` in Render Environment Variables.
3. Add the Render URL (`https://...onrender.com`) to GitHub **Settings -> Secrets and variables -> Actions -> Variables** as `AI_PROXY_URL`.

## Option C: Local / Docker / Cloud Run
```bash
export GEMINI_API_KEY="<your-server-side-key>"
export PORT=8080
node server.js
```
Verify health (never reveals the key):
```bash
curl http://localhost:8080/health
```

When neither `AI_PROXY_URL` nor Cloudflare secrets are set, the Android app falls back to **Firebase AI Logic (`Firebase.ai` + Firebase App Check)** without embedding any Gemini API key in the APK.
