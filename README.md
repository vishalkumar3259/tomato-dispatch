# Tomato Dispatch Backend

A Spring Boot backend service for food delivery dispatch, order lifecycle management, payment webhooks, and AI-grounded customer support.

## Live Deployment

- **Interactive API Docs (Swagger UI):** `https://tomato-dispatch-56kh.onrender.com/docs`
- **Base API URL:** `https://tomato-dispatch-56kh.onrender.com/` *(Note: `/` requires a Bearer token by default; open `/docs` to explore endpoints in the browser.)*
- **Health Checks:**
  - Liveness: `GET /health`
  - Database: `GET /health/db`

## Tech Stack

- **Backend:** Java, Spring Boot, Spring Security (JWT), Springdoc OpenAPI
- **Database:** Neon PostgreSQL (pooled endpoint with HikariCP)
- **Cache / Rate Limiting:** Redis
- **AI Support:** Google Gemini API (with grounded database fallback)
- **Hosting:** Render

## Environment Variables

Copy `.env.example` to `.env` and fill in your values. Never commit `.env` to Git.

| Variable | Description | Default |
| :--- | :--- | :--- |
| `PORT` | Server port | `8080` |
| `DB_URL` | Neon PostgreSQL JDBC URL (`-pooler` host, `sslmode=require`) | *Required* |
| `DB_USER` | Database username | *Required* |
| `DB_PASSWORD` | Database password | *Required* |
| `REDIS_URL` | Redis connection URL | `redis://localhost:6379` |
| `JWT_SECRET` | Secret key for signing JWT bearer tokens | Dev placeholder |
| `WEBHOOK_SECRET` | Secret for HMAC-SHA256 payment webhook verification | Test placeholder |
| `EVAL_MODE` | Enables `/api/eval/actors` when set to `true` | `false` |
| `GEMINI_API_KEY` | Google Gemini API key for `/api/support/chat` | Empty (uses DB fallback) |
| `ADMIN_EMAIL` | Optional seed admin email | Empty |
| `ADMIN_PASSWORD` | Optional seed admin password | Empty |

## Key Endpoints

- **Health:**
  - `GET /health`
  - `GET /health/db`
- **Orders & Lifecycle:**
  - `GET /api/orders/{id}` — Retrieve current order snapshot
  - `GET /api/orders/{id}/events` — Retrieve order event history
  - `GET /api/orders/{id}/track` — Track order status
  - `POST /api/orders/{id}/accept` — Restaurant accepts order
  - `POST /api/orders/{id}/ready` — Order marked ready for pickup
  - `POST /api/orders/{id}/pickup` — Rider picks up order
  - `POST /api/orders/{id}/deliver` — Rider marks order delivered
- **Payments & Dispatch:**
  - `POST /api/payments/webhook` — Payment status webhook (HMAC-SHA256 verified)
  - `GET /api/riders/{id}/offers` — List dispatch offers for a rider
  - `POST /api/offers/{offerId}/accept` — Rider accepts an offer
- **Support Chat:**
  - `POST /api/support/chat` — Returns grounded order status and payment details (`grounded: true`) using Gemini when configured, or a deterministic DB fallback otherwise.
- **Eval:**
  - `POST /api/eval/actors` — Active only when `EVAL_MODE=true`.

## Order Lifecycle & Design Notes

Orders follow an **explicit state machine** with no background auto-delivery or simulator:
1. Newly created orders remain `PLACED` with `PENDING` payment and `rider_id: null`.
2. Transitions occur only through explicit API calls: payment webhook → restaurant accept/ready → rider offer accept → rider pickup → `POST /api/orders/{id}/deliver`.

## Local Development

```bash
# Run locally with Maven
./mvnw spring-boot:run
