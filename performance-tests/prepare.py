"""Create disposable shopping fixtures through the public QA APIs (Python 3, stdlib only)."""

import argparse
import json
import os
import re
import secrets
import time
import uuid
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def required(name):
    value = os.environ.get(name)
    if not value:
        raise SystemExit(f"Set {name} before running fixture preparation.")
    return value


def test_origin(name, environment, fallback=None):
    if name == "BASE_URL" and environment == "aws-test":
        value = os.environ.get(name) or "https://d3ovydgp2s4zbn.cloudfront.net"
    else:
        value = os.environ.get(name) or fallback or required(name)
    value = value.rstrip("/")
    if environment == "local":
        valid = re.fullmatch(r"http://(?:localhost|127\.0\.0\.1):\d{1,5}", value) and not value.endswith(":8081")
    else:
        valid = re.fullmatch(r"https://[A-Za-z0-9.-]+(?::\d{1,5})?", value)
    if not valid:
        raise SystemExit(f"{name} must be an explicit QA origin for TEST_ENV={environment}.")
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--customers", type=int, default=50)
    parser.add_argument("--stock", type=int, default=5000, help="Quantity per normal product (3 products)")
    parser.add_argument("--race-stock", type=int, default=5)
    parser.add_argument("--output", type=Path, default=Path("performance-tests/results/fixtures.json"))
    args = parser.parse_args()
    if not 1 <= args.customers or not 1 <= args.stock or not 1 <= args.race_stock:
        parser.error("Positive customers, stock and race-stock are required.")
    if args.output.exists():
        parser.error("Output exists. Use a different file for a fresh fixture set.")
    environment = required("TEST_ENV")
    if environment not in ("local", "aws-test") or required("ALLOW_TEST_WRITES") != "1":
        raise SystemExit("Fixture preparation requires an explicitly authorized isolated test environment.")
    base = test_origin("BASE_URL", environment)
    simulator = test_origin("SIMULATOR_URL", environment, base if environment == "aws-test" else None)
    if environment == "local" and base == simulator:
        raise SystemExit("Local Gateway and Payment Simulator must have distinct ports.")
    password = required("TEST_PASSWORD")
    admin_email, admin_password = required("ADMIN_EMAIL"), required("ADMIN_PASSWORD")
    auth_pause = float(os.environ.get("AUTH_PAUSE_SECONDS", "0.15"))
    if auth_pause < 0:
        raise SystemExit("AUTH_PAUSE_SECONDS must be non-negative.")
    run_id = uuid.uuid4().hex[:12]
    opener = build_opener(NoRedirects())

    def call(method, path, *, bearer=None, body=None, key=None, expected=(200,)):
        url = path if path.startswith("http") else base + "/api/v1" + path
        headers = {"Accept": "application/json", "X-Request-Id": "perf-prepare-" + uuid.uuid4().hex}
        if bearer:
            headers["Authorization"] = "Bearer " + bearer
        if key:
            headers["Idempotency-Key"] = key
        if body is not None:
            headers["Content-Type"] = "application/json"
        request = Request(url, method=method, headers=headers,
                          data=None if body is None else json.dumps(body).encode("utf-8"))
        try:
            response = opener.open(request, timeout=15)
        except HTTPError as exc:
            response = exc
        with response:
            raw = response.read()
            try:
                payload = json.loads(raw) if raw else {}
            except ValueError:
                payload = {}
            if response.status not in expected:
                error = payload.get("error") if isinstance(payload, dict) else None
                code = error.get("code", "") if isinstance(error, dict) else ""
                raise RuntimeError(f"{method} {path.split('?')[0]} returned {response.status} {code}; "
                                   f"requestId={headers['X-Request-Id']}")
            return payload.get("data", payload)

    def login(email, kind, secret):
        token = call("POST", "/identity/auth/login", body={"email": email, "password": secret,
                                                          "accountType": kind})["accessToken"]
        time.sleep(auth_pause)
        return token

    def register(kind, suffix):
        email = f"perf-{run_id}-{suffix}@example.test"
        phone = "098" + str(secrets.randbelow(10_000_000)).zfill(7)
        body = {"email": email, "fullName": f"Performance {run_id} {suffix}", "phoneNumber": phone,
                "password": password, "confirmPassword": password}
        route = "/identity/auth/register-seller" if kind == "SELLER" else "/identity/auth/register"
        user = call("POST", route, body=body, expected=(201,))
        time.sleep(auth_pause)
        return email, phone, user["userId"]

    def wait_for(label, fetch, predicate, seconds=60):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            value = fetch()
            if predicate(value):
                return value
            time.sleep(1)
        raise RuntimeError(f"Fixture did not become ready: {label}")

    if environment == "local":
        if call("GET", simulator + "/__sim/health").get("status") != "UP":
            raise RuntimeError("Payment Simulator is not ready.")
    else:
        # CloudFront only needs to expose the customer payment routes, not /__sim/*.
        probe_url = simulator + "/pay/perf-probe-" + uuid.uuid4().hex
        try:
            probe = opener.open(Request(probe_url, method="GET"), timeout=15)
        except HTTPError as exc:
            probe = exc
        with probe:
            page = probe.read().decode("utf-8", errors="replace")
            if (probe.status != 404 or "text/html" not in probe.headers.get("Content-Type", "")
                    or "Không tìm thấy phiên thanh toán giả lập" not in page):
                raise RuntimeError("The configured public origin did not render the expected Simulator page.")
    categories = call("GET", "/categories")
    province = call("GET", "/identity/regions/provinces")[0]["code"]
    ward = call("GET", f"/identity/regions/provinces/{quote(province)}/wards")[0]["code"]
    admin = login(admin_email, "ADMIN", admin_password)
    seller_email, _, seller_id = register("SELLER", "seller")
    call("POST", f"/identity/admin/sellers/{seller_id}/approve", bearer=admin, expected=(200, 204))
    seller = login(seller_email, "SELLER", password)

    def product(suffix, stock):
        name = f"Performance {run_id} {suffix}"
        record = call("POST", "/seller/products", bearer=seller, key=str(uuid.uuid4()), expected=(201,), body={
            "productName": name, "categoryId": categories[0]["categoryId"], "priceVnd": 100000,
            "initialStock": stock, "description": "Disposable performance fixture", "status": "SELLING",
            "media": [{"objectKey": "qa-placeholder.jpg", "mediaType": "IMAGE", "sortOrder": 1, "isCover": True}],
        })
        product_id = record["productId"]
        wait_for(name, lambda: call("GET", f"/products/{product_id}", expected=(200, 404)),
                 lambda data: isinstance(data, dict) and data.get("availableQuantity") == stock)
        return {"id": product_id, "name": name, "stock": stock}

    products = [product(f"catalog-{i}", args.stock) for i in range(1, 4)]
    race_product = product("race", args.race_stock)
    replay_product = product("replay", 1)
    for item in products:
        wait_for("search index", lambda: call("GET", "/products?size=20&q=" + quote(item["name"])),
                 lambda data: isinstance(data, list) and any(row.get("productId") == item["id"] for row in data))
    print(f"Prepared Seller and {len(products) + 2} products (run {run_id}).", flush=True)

    customers = []
    for index in range(args.customers):
        email, phone, _ = register("CUSTOMER", str(index + 1))
        token = login(email, "CUSTOMER", password)
        address = call("POST", "/identity/customers/me/addresses", bearer=token, expected=(201,), body={
            "recipientName": "Performance QA", "recipientPhone": phone, "provinceCode": province,
            "wardCode": ward, "addressDetail": "Disposable performance fixture " + run_id,
        })
        customers.append({"email": email, "addressId": address["addressId"]})
        if (index + 1) % 10 == 0 or index + 1 == args.customers:
            print(f"Prepared {index + 1}/{args.customers} customers.", flush=True)

    fixture = {"runId": run_id, "environment": environment, "baseUrl": base, "simulatorUrl": simulator,
               "sellerEmail": seller_email, "customers": customers, "products": products,
               "raceProduct": race_product, "replayProduct": replay_product}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    # The manifest contains synthetic account identifiers only. Tokens and passwords are kept in memory.
    with args.output.open("x", encoding="utf-8") as file:
        json.dump(fixture, file, indent=2)
        file.write("\n")
    print(f"Fixture manifest: {args.output.resolve()}", flush=True)


if __name__ == "__main__":
    main()
