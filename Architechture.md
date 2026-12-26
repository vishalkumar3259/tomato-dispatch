# 🍅 Tomato Dispatch: System Architecture

Tomato Dispatch is a Spring Boot backend for food delivery. It dispatches orders, tracks each one through its lifecycle, verifies payment webhooks, and answers customer support questions using live order data.

---

## 1. The Big Picture

Every request passes through the security filter first. From there it's routed to the right controller, and anything that needs data goes through a small, shared connection pool.


```text
          Client / Swagger UI (/docs)
                      |
                      v
          Security Filter (JWT)
                      |
                      v
          Rate Limiter  <------>  Redis
                      |
                      v
                 Controllers
     Orders | Webhook | Chat | Eval
                      |          \
                      v           v
            HikariCP Pool      Gemini API
                      |        (DB fallback if it fails)
                      v
              Neon PostgreSQL
```


### Worth knowing

- **Public routes:** `/docs`, `/health` and `/health/db` don't need a token.
- **Payments:** each webhook is checked with an HMAC-SHA256 signature.
- **Support chat never goes silent:** if Gemini is unavailable, the reply is built from the database and marked `source: fallback`.
- **Database:** we connect through Neon's `-pooler` endpoint with `sslmode=require`.
- **Eval mode:** `/api/eval/actors` is meant for testing and needs `EVAL_MODE=true`.
