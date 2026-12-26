# Tomato Dispatch: System Architecture

Spring Boot backend for food delivery dispatch, with HMAC-SHA256 payment webhooks, Redis-backed rate limiting, explicit order lifecycle management, and AI-grounded customer support with a deterministic database fallback.

- **Live deployment:** https://tomato-dispatch-56kh.onrender.com/
- **Swagger UI:** https://tomato-dispatch-56kh.onrender.com/docs
- **Health probes:** `GET /health` | `GET /health/db`

## 1. System Architecture

```text
+------------------------------------------------------------------------------+
|                     CLIENT / EVALUATOR / BROWSER LAYER                       |
|                                                                              |
|  Swagger UI (/docs)       API Consumers / Evaluators     Health Probes       |
|  OpenAPI spec and docs    REST + Bearer JWT + HMAC       GET /health         |
|                                                          GET /health/db      |
+--------------------------------------+---------------------------------------+
                                       |
                                       | HTTPS / REST
                                       v
+------------------------------------------------------------------------------+
|                  RENDER WEB SERVICE (Spring Boot Runtime)                    |
|                                                                              |
|  +------------------------------------------------------------------------+  |
|  | Security Filter Chain                                                  |  |
|  | - Stateless JWT Bearer auth on protected routes                        |  |
|  | - Public allowlist: /docs, /health, /health/db                         |  |
|  +-----------------------------------+------------------------------------+  |
|                                      v                                       |
|  +------------------------------------------------------------------------+  |
|  | Redis Rate Limiting Filter (REDIS_URL)                                 |  |
|  | - Per-client / burst limits enforced before controller execution       |  |
|  +-----------------------------------+------------------------------------+  |
|                                      v                                       |
|  +------------------------------------------------------------------------+  |
|  | Controllers                                                            |  |
|  | - Order & Tracking    /api/orders/*                                    |  |
|  | - Rider Offers        /api/riders/*, /api/offers/*                     |  |
|  | - Payment Webhook     /api/payments/webhook (HMAC-SHA256)              |  |
|  | - Support Chat        /api/support/chat                                |  |
|  | - Eval Actors         gated by EVAL_MODE=true                          |  |
|  +-----------------------------------+------------------------------------+  |
|                                      v                                       |
|  +------------------------------------------------------------------------+  |
|  | Spring Data JPA / Repository Layer + HikariCP Connection Pool          |  |
|  | - max-pool-size: 5    min-idle: 1      conn-timeout: 10s               |  |
|  | - validation: 3s      idle: 45s        max-life: 120s                  |  |
|  +------------------------------------------------------------------------+  |
+--------------------------------------+---------------------------------------+
                                       |
          +----------------------------+----------------------------+
          | JDBC / TLS                 | RESP / TCP                 | HTTPS / JSON
          v                            v                            v
+----------------------+    +----------------------+    +----------------------+
| NEON POSTGRESQL      |    | REDIS                |    | GOOGLE GEMINI API    |
| - Serverless pooled  |    | - Rate-limit         |    | - Grounded support   |
|   endpoint (-pooler) |    |   counters and TTLs  |    |   replies            |
| - sslmode=require    |    | - Fallback default:  |    | - Fallback: DB       |
|                      |    |   port 6379          |    |   deterministic      |
+----------------------+    +----------------------+    +----------------------+
```

## 2. Order Lifecycle and State Machine

```text
[Order Created]
       |
       v
+---------------+   POST /api/payments/webhook   +--------------------------+
| PLACED        | ------(HMAC-SHA256 verified)-->| payment_status updated   |
| rider_id: null|                                | (PENDING)                |
+-------+-------+                                +--------------------------+
        |
        | POST /api/orders/{id}/accept
        v
+---------------+
| ACCEPTED      |
+-------+-------+
        |
        | POST /api/orders/{id}/ready
        v
+---------------+
| READY         |
+-------+-------+
        |
        | GET  /api/riders/{id}/offers
        | POST /api/offers/{offerId}/accept
        | POST /api/orders/{id}/pickup
        v
+---------------+
| PICKED_UP     |
+-------+-------+
        |
        | POST /api/orders/{id}/deliver
        v
+---------------+
| DELIVERED     |  (terminal state)
+---------------+
```

**Rule:** No background simulator, cron job, or auto-delivery mutates orders. Every transition is explicit.

## 3. Support Chat Grounding and Fallback Flow

```text
POST /api/support/chat
        |
        v
1. Query PostgreSQL for live order state, payment status,
   and dispatch/event context
        |
        v
2. Check GEMINI_API_KEY and API availability
        |
        +-- Available -------> Gemini API (grounded: true) ----+
        |                                                      |
        +-- Missing / error -> Deterministic DB summary -------+
                               (fallback)                      |
                                                               v
                                                  HTTP 200 JSON response
```
