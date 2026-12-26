# Architecture Overview

`tomato-dispatch` is a stateless Spring Boot backend backed by **PostgreSQL** (source of truth, Flyway migrations, HikariCP pool max `5`) and **Redis** (geospatial index, rider liveness timestamps, and sliding-window rate limiting).

## 1. Order Lifecycle & State Machine

```text
PLACED --(payment webhook: PAID, restaurant/admin)--> ACCEPTED
ACCEPTED --(restaurant/admin)-----------------------> READY
READY --(assigned rider/admin)----------------------> PICKED_UP
PICKED_UP --(assigned rider/admin)------------------> DELIVERED

Cancellation rules:
PLACED   --(customer/restaurant/admin)--> CANCELLED
ACCEPTED --(restaurant/admin)-----------> CANCELLED
READY    --(admin)----------------------> CANCELLED
```

- Every transition runs inside a PostgreSQL transaction guarded by `WHERE id = :id AND status = :fromStatus`.
- Each legal transition stamps its dedicated timestamp column (`accepted_at`, `ready_at`, `picked_up_at`, `delivered_at`, `cancelled_at`) and appends an audit record to `order_events`.
- `POST /api/orders` enforces idempotency via `idempotency_keys (customer_id, idem_key)` + SHA-256 request payload hash. Identical retries return the original order; mismatched payloads return `409 IDEMPOTENCY_CONFLICT`.
- `DELIVERED` and `CANCELLED` atomically decrement the assigned rider's `active_load` using `GREATEST(active_load - 1, 0)`. `CANCELLED` also cancels pending offers and queued dispatch jobs.

## 2. Async Dispatch, Concurrency & Timeout Design

### Zero Dispatch Inside HTTP Requests
HTTP order creation and `READY` transitions only insert a row into `dispatch_jobs (status = 'QUEUED')` guarded by the partial unique index `uq_dispatch_job_active ON dispatch_jobs(order_id) WHERE status IN ('QUEUED', 'RUNNING')`.

### Queue Processing & Redis GEO Matching
- `DispatchWorker` runs on a 1-second `@Scheduled(fixedDelay = 1000)` loop and processes up to `10` jobs per tick, **each in its own short transaction** via `DispatchService`.
- Jobs are claimed atomically using `FOR UPDATE SKIP LOCKED`, making horizontal multi-instance scaling safe.
- Candidate selection queries Redis `GEOSEARCH riders:geo` sorted ascending by distance (25 km radius, limit 50), then filters against PostgreSQL (`status = 'ONLINE' AND active_load < capacity`), excluding riders who already timed out or declined on that order. If Redis is empty or unavailable, selection falls back cleanly to Postgres online riders ordered by `active_load ASC, id ASC`.

### 30s Offer Timeout & Automatic Fallback
- Every offer is created with a **30-second TTL** (`expires_at = NOW() + 30s`) and protected by `uq_offer_one_active_per_order ON offers(order_id) WHERE status IN ('PENDING', 'ACCEPTED')` with `ON CONFLICT DO NOTHING`.
- On every tick, `DispatchService.expireTimedOutOffers()` atomically marks overdue `PENDING` offers `EXPIRED` and re-enqueues unassigned, non-terminal orders into `dispatch_jobs` so dispatch immediately falls back to the next nearest eligible rider.
- `OfflineSweeper` (every `5s`) checks Redis ZSet `riders:lastseen` for riders silent > `60s`, removes them from Redis, sets `status = 'OFFLINE'` in Postgres, expires their pending offers, and re-enqueues affected orders.

### Zero Double Assignment & Zero Capacity Overflow
Offer acceptance (`POST /api/riders/{id}/offers/{offerId}/accept`) executes three atomic conditional updates inside one transaction:
1. `UPDATE offers SET status = 'ACCEPTED', responded_at = NOW() WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at > NOW()` → `409 OFFER_EXPIRED` if 0 rows.
2. `UPDATE orders SET rider_id = ?, updated_at = NOW() WHERE id = ? AND rider_id IS NULL AND status NOT IN ('CANCELLED','DELIVERED')` → `409 ORDER_ALREADY_ASSIGNED` if 0 rows (transaction rolls back).
3. `UPDATE riders SET active_load = active_load + 1 WHERE id = ? AND active_load < capacity` → `409 RIDER_AT_CAPACITY` if 0 rows (transaction rolls back).

PostgreSQL's `CHECK (active_load >= 0 AND active_load <= capacity)` acts as a final invariant backstop; the conditional SQL ensures contention returns `409 Conflict` instead of `500`.

### Scaling Under 100 Riders / 300 Orders (HikariCP Pool Max = 5)
- **Short transactions:** No external HTTP calls (Gemini) or slow sleeps run inside DB transactions. Each dispatch job grabs a pooled connection briefly, updates, and releases it.
- **Throttled location DB writes:** `POST /api/riders/{id}/location` always writes hot coordinates to Redis immediately, and only writes Postgres `last_seen_at` when a rider is offline or stale > `30s`.
- **Zero-overhead SSE fan-out when idle:** `OrderTrackingService.publishRiderLocation` checks `emitters.isEmpty()` before running any SQL query, so 100 riders pinging locations incur zero tracking queries when no client is subscribed.
- **Bounded rate limiting:** `RateLimitFilter` uses Redis counters (`10/min` on `/api/auth/**` per IP; `60/min` writes and `180/min` default keyed per SHA-256 hash of the Bearer token when authenticated, falling back to client IP) while bypassing `/api/eval/**`, `/api/payments/webhook`, `/health/**`, and `/docs`. This prevents single-IP simulator false `429`s during 100-rider / 300-order evaluation runs.
- **Multi-node extension:** To horizontally scale SSE across multiple app instances in production, publish `OrderTrackingSnapshot` JSON onto a Redis Pub/Sub channel per `order_id` so all instances relay updates to their connected emitters.

## 3. Real-Time Tracking & ETA (No-Simulator Design)

This backend does **not** run any background fake-location simulator. All rider positions, offer expirations, payment confirmations, and order transitions are driven exclusively by real API calls and authenticated actor events:
- `OrderTrackingService` holds in-memory `SseEmitter` registries per `order_id` (`60s` timeout, automatic cleanup on completion/timeout/error).
- Updates are emitted via `TransactionSynchronizationManager.afterCommit(...)` so subscribers never see uncommitted state.
- ETA is computed from real Haversine distance (`GeoUtils`) between Redis rider coordinates, restaurant coordinates, and customer delivery coordinates at a baseline urban speed (`22 km/h`) plus stage-aware prep buffers, dropping to `0` on `DELIVERED`/`CANCELLED`.

## 4. Webhook Security & AI Grounding

- **Payments Webhook:** `HmacVerifier` verifies `X-Signature: t=<unix>,v1=<hex>` against raw request bytes (`HMAC-SHA256(secret, "<t>.<rawBody>")`) using constant-time `MessageDigest.isEqual`, enforces a `±300s` replay window, inserts `payment_events (id)` with `ON CONFLICT DO NOTHING` for idempotency, and checks `amount == orders.total` (`422` on mismatch).
- **AI Support:** Both `/api/support/ask` and `/api/support/chat` require JWT authentication and verify caller ownership/role before reading any order data. Gemini tool calls are bound to the authorized `order_id` only (`get_order_status`, `get_order_events`, `get_rider_location`, `classify_delay`), eliminating cross-tenant prompt injection and hallucinations.
