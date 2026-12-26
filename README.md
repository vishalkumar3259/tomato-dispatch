# Tomato Dispatch Backend

Backend for a food-delivery dispatch system built with **Java 25**, **Spring Boot 4.2.1**, **PostgreSQL** (Neon pooled endpoint, Flyway, HikariCP max pool `5`), **Redis**, and **Google Gemini** (with grounded DB fallback).

## Live Deployment & Health Endpoints

- **Live URL:** `https://tomato-dispatch-56kh.onrender.com/` *(redirects `302` straight to `/docs`)*
- **Interactive API Docs (Swagger UI):** `https://tomato-dispatch-56kh.onrender.com/docs` (JSON spec at `/v3/api-docs`)
- **Liveness Check:** `GET /health` → `{"status":"ok"}`
- **Database Check:** `GET /health/db` → `{"status":"ok","db":1}`

## API Contract

All `/api/**` routes require `Authorization: Bearer <jwt>` except `/api/auth/**`, `/api/payments/webhook`, and `/api/eval/**` (gated by `EVAL_MODE=true`). JSON payloads use `snake_case`.

| Area | Endpoint | Notes |
| --- | --- | --- |
| Auth | `POST /api/auth/register`, `POST /api/auth/login` | Issues HS256 JWTs with `sub` = user UUID and `role` (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`). |
| Orders | `POST /api/orders` | Supports `Idempotency-Key` header (SHA-256 payload check, `409` on mismatch). Returns `id`, `status`, `total`, plus order fields. |
| Order Lookup | `GET /api/orders/{id}`, `GET /api/orders/{id}/events` | Role/ownership-checked order snapshot and chronological audit timeline. |
| Order State Machine | `POST /api/orders/{id}/status` | Body: `{"status":"ACCEPTED\|READY\|PICKED_UP\|DELIVERED\|CANCELLED","reason":"..."}`. Also supports `/accept`, `/ready`, `/pickup`, `/deliver`. Stamps `accepted_at`, `ready_at`, `picked_up_at`, `delivered_at`, `cancelled_at`. `PLACED -> ACCEPTED` requires `payment_status = PAID`. |
| Rider Location | `POST /api/riders/{id}/location`, `POST /api/riders/me/location` | Both write `(lng, lat)` to Redis GEO (`riders:geo`) and epoch ms to ZSet (`riders:lastseen`). Background sweeper marks riders `OFFLINE` after 60s of silence and expires pending offers. |
| Offers | `GET /api/riders/{id}/offers` | Returns `{"offers":[{"offer_id","order_id","status","expires_at"}]}` for active `PENDING`, unexpired offers. |
| Offer Accept | `POST /api/riders/{id}/offers/{offerId}/accept` *(alias: `POST /api/offers/{offerId}/accept`)* | Atomic guards prevent double assignment, expired accepts (30s TTL), and capacity overflow (`409`, never `500`). Returns snake_case `offer_id`, `order_id`, `rider_id`, `status` and logs `OFFER_ACCEPTED` in `order_events`. |
| Live Tracking | `GET /api/orders/{id}/track` | `text/event-stream` (SSE) emitting initial + live `order-status` events with `status`, `payment_status`, `rider_location`, `distance_km`, `eta_seconds`, and `eta_minutes`. |
| Payments Webhook | `POST /api/payments/webhook` | Public endpoint verifying `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<rawBody>")>` with `WEBHOOK_SECRET` (default `whsec_aiopen_r2_test`), 300s timestamp tolerance, idempotent `payment_events` dedupe, and exact amount match (`422` on mismatch). |
| AI Support | `POST /api/support/ask` *(alias: `POST /api/support/chat`)* | Auth & ownership checked. Runs grounded PostgreSQL + Redis tool calls (`get_order_status`, `get_order_events`, `get_rider_location`, `classify_delay`) with Gemini function calling and deterministic fallback, returning `reply`, `eta_seconds`, `delay_reason`, `delay_classification`, `tools_called`, and `grounded: true`. |
| Eval Hook | `POST /api/eval/actors` | Active only when `EVAL_MODE=true` (`404` otherwise). Accepts `{"riders":n,"restaurants":n,"customers":n,"near":{"lat","lng"},"rider_capacity":2}` and returns `{"riders":[{"id","token","capacity"}],"restaurants":[{"id","token"}],"customers":[{"id","token"}]}`. Seeds created riders into Redis GEO / `lastseen`. |

## Environment Variables

Copy `.env.example` to `.env` and fill in your values. Never commit `.env` to Git.

| Variable | Description | Default |
| :--- | :--- | :--- |
| `PORT` | Server port | `8080` |
| `DB_URL` | Neon PostgreSQL JDBC URL (`-pooler` host, `sslmode=require`) | *Required* |
| `DB_USER` | Database username | *Required* |
| `DB_PASSWORD` | Database password | *Required* |
| `REDIS_URL` | Redis connection URL (`rediss://` for Upstash TLS) | `redis://localhost:6379` |
| `JWT_SECRET` | Secret key for signing HS256 JWT bearer tokens (32+ chars) | Dev placeholder |
| `WEBHOOK_SECRET` | Secret for HMAC-SHA256 payment webhook verification | `whsec_aiopen_r2_test` |
| `EVAL_MODE` | Enables `/api/eval/actors` when set to `true` | `false` |
| `GEMINI_API_KEY` | Google Gemini API key for `/api/support/ask` & `/api/support/chat` | Empty (uses DB fallback) |
| `GEMINI_MODEL` | Gemini model ID | `gemini-3.5-flash-lite` |
| `ADMIN_EMAIL` | Optional seed admin email | Empty |
| `ADMIN_PASSWORD` | Optional seed admin password | Empty |

## SSE vs WebSocket & No-Simulator Design

- **SSE over WebSocket:** `GET /api/orders/{id}/track` uses Server-Sent Events (`text/event-stream`) because tracking updates are strictly server-to-client (order status transitions, payment confirmation, rider location updates, and recomputed ETA). SSE works cleanly over standard HTTP behind Render's proxy with automatic reconnection. Rider location ingestion uses stateless `POST` pings.
- **No built-in simulator:** Orders follow an explicit state machine with zero fake background delivery/location simulators inside the Spring Boot app. Transitions happen only through real API calls.

## Rate Limiting

`RateLimitFilter` enforces Redis-backed sliding-window limits with `X-RateLimit-Limit`, `X-RateLimit-Remaining`, and `Retry-After` headers:
- `/api/auth/**`: `10 req/min` per client IP (brute-force protection).
- Write endpoints (`POST /api/orders`, `POST .../location`): `60 req/min` per authenticated Bearer token hash (falling back to IP when unauthenticated), so 100+ simulated riders behind a single evaluator IP each get their own bucket without false `429`s.
- Other `/api/**` endpoints: `180 req/min` per authenticated token hash (or IP).
- `/api/eval/**`, `/api/payments/webhook`, `/health/**`, and `/docs` are bypassed.

## Local Setup, Tests & Standalone Simulator

1. Copy `.env.example` to `.env` and fill in Postgres, Redis, and secret values.
2. Run the full test suite (or just unit/concurrency tests without DB):
   ```powershell
   .\mvnw.cmd test
   .\mvnw.cmd test "-Dtest=PaymentWebhookTest,OfferControllerTest,OrderStateTransitionTest,DispatchConcurrencyTest,ComplianceContractsTest,RateLimitFilterTest"
   ```
3. Run locally:
   ```powershell
   .\mvnw.cmd spring-boot:run
   ```
4. Docker build (matches Render deployment, `-Xmx300m`):
   ```powershell
   docker build -t tomato-dispatch .
   ```
5. Standalone external simulator (G2 — zero third-party Python dependencies, kept outside `src/`):
   ```powershell
   # Quick smoke run (5 riders, 10 orders)
   python scripts/simulator.py --base-url http://localhost:8080 --riders 5 --orders 10

   # Full benchmark (100 moving riders, 200 orders)
   python scripts/simulator.py --base-url http://localhost:8080 --riders 100 --orders 200
   ```

## AI Usage Log

- **Runtime AI Feature:** `SupportChatService` uses Gemini (`GEMINI_MODEL`, default `gemini-3.5-flash-lite`) with function calling bound strictly to authorized DB/Redis tool outputs (`get_order_status`, `get_order_events`, `get_rider_location`, `classify_delay`). When `GEMINI_API_KEY` is unset, quota-exhausted (`429`), or unreachable (`404`/network error), it falls back deterministically to the same grounded DB/Redis tool outputs with zero fabricated fields.
- **Development Assistance:** Antigravity assisted with the contract compliance audit, additive endpoint implementations (`POST /api/orders/{id}/status`, `POST /api/support/ask`, SSE ETA streaming, Redis GEO dispatch/30s fallback, eval hook schema, per-token rate limiting, root `/` redirect to `/docs`), standalone G2 simulator, unit/concurrency tests, and documentation updates.
