# Emergency SOS Cloudflare Worker (Free Tier)

Replaces Firebase Cloud Functions (`sendSosAlertToGuardians`, `linkGuardianWithPairingCode`, `revokeGuardianAccess`) so the Emergency SOS Communication App stays 100% on the **Firebase Spark (Free)** plan and **Cloudflare Workers Free** plan.

## Endpoints

- `GET /health` — Health check.
- `POST /sos/notify` — Authenticated victim triggers one-time high-priority FCM HTTP v1 alert per SOS session.
- `POST /guardian/link` — Authenticated guardian redeems a 6-character, 10-minute single-use pairing code.
- `POST /guardian/revoke` — Guardian or victim revokes guardian device token(s) and `authorized_guardians` read access.

## Required Encrypted Secret

- `FIREBASE_SERVICE_ACCOUNT_JSON` — Full JSON contents of a Firebase Service Account key (set via `npx wrangler secret put FIREBASE_SERVICE_ACCOUNT_JSON`). Never commit this file to Git.

## Setup & Deploy

```powershell
cd cloudflare-worker
npm install
npm test
npx wrangler login
npx wrangler secret put FIREBASE_SERVICE_ACCOUNT_JSON
npx wrangler deploy
```
