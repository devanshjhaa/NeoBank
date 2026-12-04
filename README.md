# NeoBank

Closed-loop INR digital wallet system. Ledger-first accounting, idempotent transactions, distributed locking, event-driven processing.

## Structure

```
NeoBank/
backend/     Spring Boot 4 + Java 25
frontend/    Next.js web UI (product flows remain incomplete)
docs/        Project report, system design
```

## Quick Start

Copy `backend/.env.example` to `backend/.env` and add local development values. Spring Boot loads this ignored properties file for local runs; Docker Compose uses it for environment substitution. Never put credentials in tracked configuration. The empty signing-secret and database-password fields must be populated before startup. Keep `GEMINI_API_KEY=no-key-set` to leave NeoBot disabled until you add its key locally. When you have Razorpay **test-mode** credentials, add them only to `backend/.env` as `RAZORPAY_KEY_ID` and `RAZORPAY_KEY_SECRET`, then set `RAZORPAY_ENABLED=true`. Live Razorpay keys are rejected by this demo integration.

```bash
cd backend
docker compose up -d postgres redis
./mvnw spring-boot:run
```

Compose service names are `postgres`, `redis`, and `backend`; Docker Desktop may display their explicit container names as `neobank-postgres`, `neobank-redis`, and `neobank-backend`. The backend connects to `postgres` and `redis` by service DNS name on the Compose network.
This quick start runs the backend on the host and starts only its dependencies. To run the complete containerized stack instead, use `docker compose up -d --build` and omit `./mvnw spring-boot:run`.

See [backend/README.md](backend/README.md) for full setup.
See [docs/PROJECT_REPORT.md](docs/PROJECT_REPORT.md) for system design.

## Runtime configuration

The backend requires `POSTGRES_PASSWORD`, `RESEND_API_KEY`, `FAST2SMS_API_KEY`, `JWT_SECRET` (at least 32 UTF-8 bytes), `GOOGLE_CLIENT_ID`, and the dedicated `RAZORPAY_WEBHOOK_SECRET` (at least 32 UTF-8 bytes). Keep real values outside the repository; required signing secrets have no fallback, and missing or undersized signing secrets are rejected at startup. `GEMINI_API_KEY` is optional and enables NeoBot when set. Razorpay order creation and Checkout verification are test-mode only and disabled by default; the configured maximum order amount is `TOPUP_MAX_AMOUNT_PAISE` (default 1,000,000 paise / ₹10,000). Razorpay webhooks are verified over the exact raw body and durably deduplicated. A scheduled reconciler checks known open provider orders using Razorpay's order-payments API, with durable leases and retry backoff capped at one hour. It posts only authoritative, matching captures through the same atomic journal path; non-captured payments remain uncredited, and mismatches or additional captures require review. Ambiguous order-creation outcomes are recovered by searching Razorpay for the intent's deterministic receipt; if no order is found, the intent stays `ORDER_UNKNOWN` and is retried indefinitely without creating a replacement order. Recovery only persists one order after receipt, ID, amount, currency, and status validation. Poll intervals, batch sizes, and lease durations are configurable with `RAZORPAY_RECONCILIATION_*` and `RAZORPAY_ORDER_RECOVERY_*`. `CAPTURED_POSTED` does not mean that the provider has settled funds to the platform's bank. The legacy `/topup/confirm` and `/webhooks/topup/confirm` endpoints remain retired.

Administrative access is granted through the backend `user_roles` table by a trusted database operator; account tier and client-supplied JWT claims do not grant admin access. There is no self-service admin-role assignment endpoint.

For a deployed browser frontend, set `APP_CORS_ALLOWED_ORIGINS` to a comma-separated list of trusted HTTPS origins (for example, `https://wallet.example.com`). Localhost origins are the development default.

GitHub Actions runs backend tests on Java 25 and frontend lint/build checks on pushes and pull requests.

The backend exposes detail-free liveness and readiness probes at `/api/v1/livez` and `/api/v1/readyz` for deployment health checks.

Redis-backed fixed-window defaults are 60 requests/minute generally, 5 OTP requests per phone per 15 minutes, 10 chat requests/minute, and 20 financial writes/minute. PREMIUM and ADMIN accounts receive a configurable 2x multiplier for general, chat, and financial-write limits. Unauthenticated limits use the client address, so production reverse proxies must overwrite forwarded-address headers and the backend must remain reachable only through that trusted proxy. Compose binds backend, PostgreSQL, and Redis ports to localhost.
