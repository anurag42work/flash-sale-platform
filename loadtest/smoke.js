// Smoke test of the live system (step 3.3): ONE user goes through the whole happy path once.
// Not a load test (that's Day 4): it answers "does the deployed system work end to end?".
//
//   k6 run -e BASE_URL=https://<your-domain> loadtest/smoke.js        (PowerShell, from the laptop)
//   k6 run -e BASE_URL=http://localhost:8080 loadtest/smoke.js        (against run-local.sh services)
//
// Flow: register -> login -> find a product with stock -> order 1 with an Idempotency-Key -> send the same request
// again (must return the SAME order: duplicate-order protection) -> poll until payment decided.
// CONFIRMED and FAILED both pass: the mock provider declines ~10 % of payments on purpose.
//
// Side effects on the target: 1 new user (smoke-<uuid>@example.com) and 1 order; a CONFIRMED order takes 1 item of
// stock. No product is created (that needs an admin): run scripts/vm/e2e-flow.sh on the VM if no product has stock.
// Rate limits: 1 login (limit 5/min per IP) and 2 order POSTs (burst 5) per run.
import http from 'k6/http';
import { check, fail, group, sleep } from 'k6';

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');
const POLL_SECONDS = 30;
const JSON_HEADERS = { 'Content-Type': 'application/json' };

export const options = {
  vus: 1,
  iterations: 1,
  // Any failed check or unexpected HTTP status fails the run (exit code 99), so it can gate a pipeline later.
  // No latency threshold yet: there is no measured baseline (Day 4 sets one from data).
  thresholds: {
    checks: ['rate==1.0'],
    http_req_failed: ['rate==0'],
  },
};

// Fail the run with a readable reason (status + start of the body) when a check doesn't hold.
function must(res, what, expectedStatus) {
  const ok = check(res, { [`${what}: HTTP ${expectedStatus}`]: (r) => r.status === expectedStatus });
  if (!ok) {
    fail(`${what}: expected HTTP ${expectedStatus}, got ${res.status} ${String(res.body).slice(0, 300)}`);
  }
  return res;
}

function auth(token, extra = {}) {
  return { headers: Object.assign({ Authorization: `Bearer ${token}` }, JSON_HEADERS, extra) };
}

export default function () {
  const email = `smoke-${crypto.randomUUID()}@example.com`;
  const password = crypto.randomUUID();
  let token;
  let product;
  let orderId;

  group('1. register', () => {
    must(http.post(`${BASE_URL}/api/auth/register`, JSON.stringify({ email, password }),
      { headers: JSON_HEADERS, tags: { name: 'POST /api/auth/register' } }), 'register', 201);
  });

  group('2. login', () => {
    const res = must(http.post(`${BASE_URL}/api/auth/login`, JSON.stringify({ email, password }),
      { headers: JSON_HEADERS, tags: { name: 'POST /api/auth/login' } }), 'login', 200);
    token = res.json('accessToken');
    check(token, { 'login: has an access token': (t) => typeof t === 'string' && t.length > 0 }) ||
      fail('login: no accessToken in the response');
  });

  group('3. find a product with stock', () => {
    // Newest first: products created by e2e-flow.sh (10 in stock) are the most likely to have stock left.
    const list = must(http.get(`${BASE_URL}/api/products?page=0&size=20&sort=id,desc`,
      { tags: { name: 'GET /api/products' } }), 'list products', 200);
    const candidates = list.json('content') || [];
    for (const p of candidates) {
      const detail = must(http.get(`${BASE_URL}/api/products/${p.id}`,
        { tags: { name: 'GET /api/products/{id}' } }), 'product detail', 200);
      if (detail.json('available') >= 1) {
        product = detail.json();
        break;
      }
    }
    check(product, { 'a product has stock': (p) => p !== undefined }) ||
      fail(`none of the ${candidates.length} newest products has stock: run scripts/vm/e2e-flow.sh on the VM to create one`);
    console.log(`product ${product.id} (${product.sku}), available ${product.available}`);
  });

  group('4. order with an Idempotency-Key, then the same request again', () => {
    const key = crypto.randomUUID();
    const body = JSON.stringify({ items: [{ productId: product.id, quantity: 1 }] });
    const params = Object.assign(auth(token, { 'Idempotency-Key': key }), { tags: { name: 'POST /api/orders' } });

    const first = must(http.post(`${BASE_URL}/api/orders`, body, params), 'create order', 202);
    orderId = first.json('id');
    check(first, { 'order is PENDING': (r) => r.json('status') === 'PENDING' });

    // A client retry (e.g. after a timeout): must NOT create a second order.
    const retry = must(http.post(`${BASE_URL}/api/orders`, body, params), 'retry same key', 202);
    check(retry, {
      'retry returns the same order id': (r) => r.json('id') === orderId,
      'retry is marked Idempotent-Replayed': (r) => r.headers['Idempotent-Replayed'] === 'true',
    });
    console.log(`order ${orderId} accepted; retry with the same key -> ${retry.json('id')}`);
  });

  group('5. wait for the payment decision', () => {
    const started = Date.now();
    let status = 'PENDING';
    while (status === 'PENDING' && Date.now() - started < POLL_SECONDS * 1000) {
      sleep(1);
      const res = must(http.get(`${BASE_URL}/api/orders/${orderId}`,
        Object.assign(auth(token), { tags: { name: 'GET /api/orders/{id}' } })), 'get order', 200);
      status = res.json('status');
    }
    const seconds = ((Date.now() - started) / 1000).toFixed(1);
    check(status, { 'payment decided (CONFIRMED or FAILED)': (s) => s === 'CONFIRMED' || s === 'FAILED' }) ||
      fail(`order ${orderId} still ${status} after ${POLL_SECONDS} s`);
    console.log(`order ${orderId} ${status} after ~${seconds} s of polling`);
  });
}
