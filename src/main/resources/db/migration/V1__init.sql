CREATE TABLE users (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email         VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    role          VARCHAR(20) NOT NULL CHECK (role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE customers (
    id   UUID PRIMARY KEY REFERENCES users(id),
    name VARCHAR(120) NOT NULL,
    lat  DOUBLE PRECISION NOT NULL,
    lng  DOUBLE PRECISION NOT NULL
);

CREATE TABLE restaurants (
    id   UUID PRIMARY KEY REFERENCES users(id),
    name VARCHAR(120) NOT NULL,
    lat  DOUBLE PRECISION NOT NULL,
    lng  DOUBLE PRECISION NOT NULL
);

CREATE TABLE riders (
    id           UUID PRIMARY KEY REFERENCES users(id),
    name         VARCHAR(120) NOT NULL,
    capacity     INT NOT NULL DEFAULT 2 CHECK (capacity > 0),
    active_load  INT NOT NULL DEFAULT 0,
    status       VARCHAR(10) NOT NULL DEFAULT 'OFFLINE' CHECK (status IN ('ONLINE','OFFLINE')),
    last_seen_at TIMESTAMPTZ,
    CONSTRAINT rider_load_within_capacity CHECK (active_load >= 0 AND active_load <= capacity)
);

CREATE TABLE orders (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id    UUID NOT NULL REFERENCES customers(id),
    restaurant_id  UUID NOT NULL REFERENCES restaurants(id),
    rider_id       UUID REFERENCES riders(id),
    status         VARCHAR(20) NOT NULL DEFAULT 'PLACED'
                   CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
    payment_status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING','PAID')),
    total          NUMERIC(12,2) NOT NULL CHECK (total >= 0),
    delivery_lat   DOUBLE PRECISION NOT NULL,
    delivery_lng   DOUBLE PRECISION NOT NULL,
    items          JSONB NOT NULL DEFAULT '[]',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    accepted_at    TIMESTAMPTZ,
    ready_at       TIMESTAMPTZ,
    picked_up_at   TIMESTAMPTZ,
    delivered_at   TIMESTAMPTZ,
    cancelled_at   TIMESTAMPTZ,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_orders_status ON orders(status);
CREATE INDEX idx_orders_rider  ON orders(rider_id) WHERE rider_id IS NOT NULL;

CREATE TABLE idempotency_keys (
    customer_id  UUID NOT NULL,
    idem_key     VARCHAR(100) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    order_id     UUID REFERENCES orders(id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (customer_id, idem_key)
);

CREATE TABLE payment_events (
    id          VARCHAR(100) PRIMARY KEY,
    order_id    UUID NOT NULL,
    amount      NUMERIC(12,2) NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE offers (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id     UUID NOT NULL REFERENCES orders(id),
    rider_id     UUID NOT NULL REFERENCES riders(id),
    status       VARCHAR(12) NOT NULL DEFAULT 'PENDING'
                 CHECK (status IN ('PENDING','ACCEPTED','EXPIRED','DECLINED','CANCELLED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL,
    responded_at TIMESTAMPTZ
);
-- only ONE active offer per order: the core of double-assignment protection
CREATE UNIQUE INDEX uq_offer_one_active_per_order ON offers(order_id)
    WHERE status IN ('PENDING','ACCEPTED');
CREATE INDEX idx_offers_rider_pending ON offers(rider_id) WHERE status = 'PENDING';
CREATE INDEX idx_offers_expiry ON offers(expires_at) WHERE status = 'PENDING';

CREATE TABLE dispatch_jobs (
    id         BIGSERIAL PRIMARY KEY,
    order_id   UUID NOT NULL REFERENCES orders(id),
    status     VARCHAR(10) NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','DONE')),
    attempts   INT NOT NULL DEFAULT 0,
    run_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_dispatch_job_active ON dispatch_jobs(order_id)
    WHERE status IN ('QUEUED','RUNNING');
CREATE INDEX idx_dispatch_jobs_ready ON dispatch_jobs(run_at) WHERE status = 'QUEUED';

CREATE TABLE order_events (
    id         BIGSERIAL PRIMARY KEY,
    order_id   UUID NOT NULL REFERENCES orders(id),
    type       VARCHAR(40) NOT NULL,
    data       JSONB NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_order_events_order ON order_events(order_id, created_at);
