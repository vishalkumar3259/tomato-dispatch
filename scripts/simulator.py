#!/usr/bin/env python3
"""
Standalone external load & end-to-end simulator for Tomato Dispatch (G2).

Zero third-party dependencies (Python 3.9+ stdlib only).
Spawns eval actors via POST /api/eval/actors, simulates moving riders pinging
every 5s, creates orders with Idempotency-Key, sends HMAC-SHA256 signed payment
webhooks, advances orders ACCEPTED -> READY -> PICKED_UP -> DELIVERED, checks
SSE tracking ETA and grounded AI support, and asserts:
  - 0 duplicate order assignments
  - 0 rider capacity overflows
  - 0 HTTP 5xx responses

Usage:
  # Quick smoke run (5 riders, 10 orders)
  python scripts/simulator.py --base-url http://localhost:8080 --riders 5 --orders 10

  # Full G2 benchmark (100 moving riders, 200 orders)
  python scripts/simulator.py --base-url http://localhost:8080 --riders 100 --orders 200
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import random
import threading
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor, as_completed
from typing import Any


class Metrics:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.orders_created = 0
        self.webhooks_paid = 0
        self.webhooks_replayed = 0
        self.orders_ready = 0
        self.offers_accepted = 0
        self.offers_conflict_409 = 0
        self.orders_delivered = 0
        self.location_pings = 0
        self.errors_429 = 0
        self.errors_5xx = 0
        self.other_errors = 0
        self.order_to_rider: dict[str, str] = {}
        self.double_assignments = 0
        self.rider_active: dict[str, int] = {}
        self.rider_max_active: dict[str, int] = {}
        self.capacity_overflows = 0

    def record_status(self, status: int) -> None:
        with self.lock:
            if status == 429:
                self.errors_429 += 1
            elif status >= 500:
                self.errors_5xx += 1
            elif status >= 400 and status != 409:
                self.other_errors += 1

    def record_assignment(self, order_id: str, rider_id: str, capacity: int) -> None:
        with self.lock:
            prev = self.order_to_rider.get(order_id)
            if prev is not None and prev != rider_id:
                self.double_assignments += 1
            self.order_to_rider[order_id] = rider_id

            active = self.rider_active.get(rider_id, 0) + 1
            self.rider_active[rider_id] = active
            self.rider_max_active[rider_id] = max(self.rider_max_active.get(rider_id, 0), active)
            if active > capacity:
                self.capacity_overflows += 1
            self.offers_accepted += 1

    def record_delivery(self, rider_id: str) -> None:
        with self.lock:
            self.rider_active[rider_id] = max(0, self.rider_active.get(rider_id, 0) - 1)
            self.orders_delivered += 1


def http_json(
    method: str,
    url: str,
    body: dict[str, Any] | None = None,
    raw_body: bytes | None = None,
    headers: dict[str, str] | None = None,
    timeout: float = 15.0,
) -> tuple[int, Any]:
    req_headers = {"Accept": "application/json"}
    if headers:
        req_headers.update(headers)
    data = raw_body
    if data is None and body is not None:
        data = json.dumps(body, separators=(",", ":")).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json")
    elif data is not None:
        req_headers.setdefault("Content-Type", "application/json")

    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            try:
                return resp.status, json.loads(raw) if raw else {}
            except json.JSONDecodeError:
                return resp.status, raw
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        try:
            return err.code, json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            return err.code, raw


def sign_webhook(secret: str, raw_body: bytes) -> str:
    ts = int(time.time())
    signed_payload = f"{ts}.".encode("utf-8") + raw_body
    digest = hmac.new(secret.encode("utf-8"), signed_payload, hashlib.sha256).hexdigest()
    return f"t={ts},v1={digest}"


def sample_sse_track(base_url: str, order_id: str, token: str) -> str:
    url = f"{base_url}/api/orders/{order_id}/track"
    req = urllib.request.Request(
        url,
        headers={"Authorization": f"Bearer {token}", "Accept": "text/event-stream"},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            lines: list[str] = []
            for _ in range(8):
                line = resp.readline().decode("utf-8", errors="replace").strip()
                if line:
                    lines.append(line)
                if line.startswith("data:"):
                    break
            return " | ".join(lines)
    except Exception as exc:
        return f"SSE check failed: {exc}"


def run_simulation(args: argparse.Namespace) -> int:
    base = args.base_url.rstrip("/")
    metrics = Metrics()
    started = time.time()

    print(f"[1/6] Checking health at {base} ...")
    s_h, health = http_json("GET", f"{base}/health")
    s_db, db = http_json("GET", f"{base}/health/db")
    if s_h != 200 or s_db != 200:
        print(f"Health check failed: /health={s_h} {health}, /health/db={s_db} {db}")
        return 1
    print(f"      /health={health}, /health/db={db}")

    print(
        f"[2/6] Creating actors via POST /api/eval/actors "
        f"(riders={args.riders}, restaurants={args.restaurants}, customers={args.customers}, capacity={args.capacity}) ..."
    )
    status, actors = http_json(
        "POST",
        f"{base}/api/eval/actors",
        body={
            "riders": args.riders,
            "restaurants": args.restaurants,
            "customers": args.customers,
            "near": {"lat": args.lat, "lng": args.lng},
            "rider_capacity": args.capacity,
        },
        timeout=60.0,
    )
    if status not in (200, 201):
        print(f"Eval hook failed ({status}): {actors}")
        print("Ensure EVAL_MODE=true is set on the target deployment.")
        return 1

    riders: list[dict[str, Any]] = actors["riders"]
    restaurants: list[dict[str, Any]] = actors["restaurants"]
    customers: list[dict[str, Any]] = actors["customers"]

    # Initialize deterministic jittered rider coordinates near city center
    rider_coords = {
        r["id"]: [
            args.lat + random.uniform(-0.015, 0.015),
            args.lng + random.uniform(-0.015, 0.015),
        ]
        for r in riders
    }
    stop_event = threading.Event()
    order_meta: dict[str, dict[str, Any]] = {}
    order_meta_lock = threading.Lock()
    delivered_event = threading.Event()

    def rider_loop(rider: dict[str, Any]) -> None:
        rid = rider["id"]
        token = rider["token"]
        cap = int(rider.get("capacity", args.capacity))
        headers = {"Authorization": f"Bearer {token}"}
        last_ping = 0.0
        pending_pickup: set[str] = set()
        pending_deliver: set[str] = set()

        while not stop_event.is_set() and not delivered_event.is_set():
            now = time.time()
            if now - last_ping >= args.ping_interval:
                coord = rider_coords[rid]
                coord[0] += random.uniform(-0.0005, 0.0005)
                coord[1] += random.uniform(-0.0005, 0.0005)
                ps, _ = http_json(
                    "POST",
                    f"{base}/api/riders/{rid}/location",
                    body={"lat": round(coord[0], 6), "lng": round(coord[1], 6)},
                    headers=headers,
                    timeout=10.0,
                )
                metrics.record_status(ps)
                if ps == 200:
                    with metrics.lock:
                        metrics.location_pings += 1
                last_ping = now

            os_code, offers_body = http_json("GET", f"{base}/api/riders/{rid}/offers", headers=headers, timeout=10.0)
            metrics.record_status(os_code)
            if os_code == 200 and isinstance(offers_body, dict):
                for offer in offers_body.get("offers", []):
                    offer_id = offer["offer_id"]
                    order_id = offer["order_id"]
                    acc_code, _ = http_json(
                        "POST",
                        f"{base}/api/riders/{rid}/offers/{offer_id}/accept",
                        headers=headers,
                        timeout=10.0,
                    )
                    if acc_code == 200:
                        metrics.record_assignment(order_id, rid, cap)
                        pending_pickup.add(order_id)
                    elif acc_code == 409:
                        with metrics.lock:
                            metrics.offers_conflict_409 += 1
                    else:
                        metrics.record_status(acc_code)

            for order_id in list(pending_pickup):
                p_code, _ = http_json(
                    "POST",
                    f"{base}/api/orders/{order_id}/status",
                    body={"status": "PICKED_UP"},
                    headers=headers,
                    timeout=10.0,
                )
                if p_code == 200:
                    pending_pickup.discard(order_id)
                    pending_deliver.add(order_id)
                elif p_code != 409:
                    metrics.record_status(p_code)

            for order_id in list(pending_deliver):
                d_code, _ = http_json(
                    "POST",
                    f"{base}/api/orders/{order_id}/status",
                    body={"status": "DELIVERED"},
                    headers=headers,
                    timeout=10.0,
                )
                if d_code == 200:
                    pending_deliver.discard(order_id)
                    metrics.record_delivery(rid)
                else:
                    metrics.record_status(d_code)

            time.sleep(0.5)

    print(f"[3/6] Starting {len(riders)} moving rider threads (ping every {args.ping_interval}s) ...")
    rider_pool = ThreadPoolExecutor(max_workers=max(1, min(len(riders), 64)))
    rider_futures = [rider_pool.submit(rider_loop, r) for r in riders]

    # Wait briefly so initial location pings land in Redis GEO
    time.sleep(1.5)

    def place_and_prepare_order(idx: int) -> str | None:
        cust = customers[idx % len(customers)]
        rest = restaurants[idx % len(restaurants)]
        cust_headers = {"Authorization": f"Bearer {cust['token']}"}
        rest_headers = {"Authorization": f"Bearer {rest['token']}"}
        total = round(150.0 + (idx % 5) * 25.0, 2)
        idem_key = f"sim-{idx}-{uuid.uuid4().hex[:8]}"
        order_payload = {
            "restaurant_id": rest["id"],
            "total": total,
            "delivery_lat": round(args.lat + random.uniform(-0.015, 0.015), 6),
            "delivery_lng": round(args.lng + random.uniform(-0.015, 0.015), 6),
            "items": [{"name": "Tomato Special", "qty": 1, "price": total}],
        }

        oc, order = http_json(
            "POST",
            f"{base}/api/orders",
            body=order_payload,
            headers={**cust_headers, "Idempotency-Key": idem_key},
        )
        metrics.record_status(oc)
        if oc not in (200, 201) or not isinstance(order, dict) or "id" not in order:
            return None

        order_id = order["id"]
        with metrics.lock:
            metrics.orders_created += 1

        # Verify idempotent replay on the very first order
        if idx == 0:
            rc, replay = http_json(
                "POST",
                f"{base}/api/orders",
                body=order_payload,
                headers={**cust_headers, "Idempotency-Key": idem_key},
            )
            if rc not in (200, 201) or replay.get("id") != order_id:
                print(f"      WARNING: Idempotency replay mismatch on order 0: {rc} {replay}")

        # Send signed payment webhook
        event_id = f"evt_sim_{idx}_{uuid.uuid4().hex[:8]}"
        raw = json.dumps(
            {"id": event_id, "type": "payment.succeeded", "data": {"order_id": order_id, "amount": total}},
            separators=(",", ":"),
        ).encode("utf-8")
        sig = sign_webhook(args.webhook_secret, raw)
        wc, _ = http_json("POST", f"{base}/api/payments/webhook", raw_body=raw, headers={"X-Signature": sig})
        metrics.record_status(wc)
        if wc == 200:
            with metrics.lock:
                metrics.webhooks_paid += 1

        # Verify webhook replay dedupe on the very first order
        if idx == 0:
            wrc, wrep = http_json("POST", f"{base}/api/payments/webhook", raw_body=raw, headers={"X-Signature": sig})
            if wrc == 200 and isinstance(wrep, dict) and wrep.get("status") == "duplicate":
                with metrics.lock:
                    metrics.webhooks_replayed += 1

        # Advance ACCEPTED -> READY
        ac, _ = http_json("POST", f"{base}/api/orders/{order_id}/status", body={"status": "ACCEPTED"}, headers=rest_headers)
        metrics.record_status(ac)
        rc, _ = http_json("POST", f"{base}/api/orders/{order_id}/status", body={"status": "READY"}, headers=rest_headers)
        metrics.record_status(rc)
        if rc == 200:
            with metrics.lock:
                metrics.orders_ready += 1

        with order_meta_lock:
            order_meta[order_id] = {"customer_token": cust["token"]}
        return order_id

    print(f"[4/6] Creating, paying, and readying {args.orders} orders concurrently ...")
    sample_order_id: str | None = None
    with ThreadPoolExecutor(max_workers=min(20, max(1, args.orders))) as order_pool:
        futures = [order_pool.submit(place_and_prepare_order, i) for i in range(args.orders)]
        for fut in as_completed(futures):
            oid = fut.result()
            if oid and sample_order_id is None:
                sample_order_id = oid

    print(f"[5/6] Waiting up to {args.timeout_seconds}s for riders to deliver all orders ...")
    deadline = time.time() + args.timeout_seconds
    while time.time() < deadline:
        with metrics.lock:
            done_count = metrics.orders_delivered
        if done_count >= metrics.orders_ready and metrics.orders_ready > 0:
            delivered_event.set()
            break
        time.sleep(2.0)

    stop_event.set()
    for fut in rider_futures:
        fut.cancel()
    rider_pool.shutdown(wait=False)

    print("[6/6] Sampling SSE tracking ETA and AI support /api/support/ask ...")
    sse_sample = "n/a"
    support_sample: Any = "n/a"
    if sample_order_id and sample_order_id in order_meta:
        tok = order_meta[sample_order_id]["customer_token"]
        sse_sample = sample_sse_track(base, sample_order_id, tok)
        sc, support_sample = http_json(
            "POST",
            f"{base}/api/support/ask",
            body={"order_id": sample_order_id, "question": "Where is my order and is it delayed?"},
            headers={"Authorization": f"Bearer {tok}"},
        )
        metrics.record_status(sc)

    elapsed = round(time.time() - started, 2)
    max_load = max(metrics.rider_max_active.values(), default=0)

    print("\n================ SIMULATION REPORT ================")
    print(f"Elapsed               : {elapsed}s")
    print(f"Orders created        : {metrics.orders_created} / {args.orders}")
    print(f"Webhooks paid         : {metrics.webhooks_paid} (replay deduped: {metrics.webhooks_replayed})")
    print(f"Orders READY          : {metrics.orders_ready}")
    print(f"Offers accepted       : {metrics.offers_accepted} (clean 409 races: {metrics.offers_conflict_409})")
    print(f"Orders DELIVERED      : {metrics.orders_delivered}")
    print(f"Location pings sent   : {metrics.location_pings}")
    print(f"Max rider active load : {max_load} (capacity limit: {args.capacity})")
    print(f"Double assignments    : {metrics.double_assignments}  (MUST be 0)")
    print(f"Capacity overflows    : {metrics.capacity_overflows}  (MUST be 0)")
    print(f"HTTP 429 rate-limited : {metrics.errors_429}")
    print(f"HTTP 5xx errors       : {metrics.errors_5xx}  (MUST be 0)")
    print(f"Other 4xx errors      : {metrics.other_errors}")
    print(f"SSE sample            : {sse_sample[:180]}")
    if isinstance(support_sample, dict):
        print(
            f"Support /ask sample   : source={support_sample.get('source')} "
            f"grounded={support_sample.get('grounded')} "
            f"delay_reason={support_sample.get('delay_reason')}"
        )
    print("===================================================\n")

    passed = (
        metrics.double_assignments == 0
        and metrics.capacity_overflows == 0
        and metrics.errors_5xx == 0
    )
    return 0 if passed else 1


def main() -> int:
    parser = argparse.ArgumentParser(description="Standalone Tomato Dispatch E2E & load simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=50)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--lat", type=float, default=12.9716)
    parser.add_argument("--lng", type=float, default=77.5946)
    parser.add_argument("--ping-interval", type=float, default=5.0)
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
    parser.add_argument("--timeout-seconds", type=int, default=120)
    return run_simulation(parser.parse_args())


if __name__ == "__main__":
    raise SystemExit(main())
