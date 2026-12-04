// Flash-sale test (step 5.1): USERS shoppers try to buy the same product (STOCK units, default 100) at the same
// moment. Proves no overselling and no duplicate orders under a real burst against the live system.
// Run it from the laptop, never on the VM. Steps + what to record: docs/deploy/oracle-vm.md section 16.
//
//   k6 run -e BASE_URL=https://<your-domain> -e PRODUCT_ID=<id> -e USERS=1000 loadtest/flash-sale.js   (repo root)
//
// Options (-e NAME=value): PRODUCT_ID (required: printed by scripts/vm/flash-sale-seed.sh), STOCK (default 100, must
// match the seed), USERS (default 1000), SIGNUP_RATE (new users per second before the sale, default 10).
//
// How one VU works (one VU = one shopper, one iteration, executor per-vu-iterations):
//   1. Sign-up phase: VU n waits n / SIGNUP_RATE seconds, then registers + logs in its own user. Spread out on
//      purpose: register + login are BCrypt (CPU-heavy) and rate-limited per IP; all at once would measure the
//      sign-up, not the sale. Each VU keeps only its own token (setup() data is copied into every VU: 5000 tokens
//      there would cost 5000 x the whole list in laptop memory).
//   2. Barrier: every VU sleeps until the same start time (setup() sets it: sign-up time + 30 s), then sends ONE
//      POST /api/orders (quantity 1, its own Idempotency-Key).
//   3. Every 10th VU then sends the SAME request again (same key, same body), right after the reply: a client
//      retry. Expected: 202 again with the same order id and Idempotent-Replayed: true. After a 409 OUT_OF_STOCK the
//      key is deleted (incident 002), so the retry is a new attempt: 409 again, or 202 if stock came back meanwhile.
//
// Pass/fail (thresholds): accepted orders <= STOCK, 0 unexpected answers (5xx, timeouts, other 4xx), 0 retries that
// did not replay the first order, 0 failed sign-ups, 0 VUs that reached the barrier late (a late VU = the sign-up
// was slower than SIGNUP_RATE: lower it, the burst was not "at the same moment"). Stock and duplicates in the
// databases are checked afterwards by scripts/vm/verify-invariants.sh.
//
// Result: a summary on screen and loadtest/results/<date>-flash-sale-<users>users.json (no URL or secrets in it).
import http from 'k6/http';
import exec from 'k6/execution';
import { check, fail, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');
const PRODUCT_ID = __ENV.PRODUCT_ID;
const STOCK = Number(__ENV.STOCK || 100);
const USERS = Number(__ENV.USERS || 1000);
const SIGNUP_RATE = Number(__ENV.SIGNUP_RATE || 10);
const RETRY_EVERY = 10; // every 10th VU retries = 10 %
const BARRIER_MARGIN_S = 30; // after the last planned sign-up, so a slow sign-up still makes it
const SIGNUP_S = Math.ceil(USERS / SIGNUP_RATE) + BARRIER_MARGIN_S;
const JSON_HEADERS = { 'Content-Type': 'application/json' };

const ORDER = 'POST /api/orders';
const RETRY = 'POST /api/orders (retry)';

const accepted = new Counter('flash_accepted'); // 202 on the first request
const outOfStock = new Counter('flash_out_of_stock'); // 409 OUT_OF_STOCK on the first request
const unexpected = new Counter('flash_unexpected'); // anything else on the first request (5xx, timeout, 429, ...)
const retryReplayed = new Counter('flash_retry_replayed'); // retry after 202: same order, Idempotent-Replayed
const retryMismatch = new Counter('flash_retry_mismatch'); // retry after 202 that did NOT replay the first order
const retryAfter409 = new Counter('flash_retry_after_409'); // retry after 409 (a new attempt, any 202/409 is fine)
// Retry after an unexpected answer (e.g. 503): the key was deleted, so the retry is a new attempt and may create the
// order (incident 015 run: 2 orders came from these retries). Counted per retry status, e.g. flash_retry_after_error{status:202}.
const retryAfterError = new Counter('flash_retry_after_error');
const signupFailed = new Counter('flash_signup_failed');
const late = new Counter('flash_late'); // VUs that reached the barrier after the start time
const sendOffset = new Trend('flash_send_offset', true); // ms between the start time and this VU's send

export const options = {
  scenarios: {
    flashSale: {
      executor: 'per-vu-iterations',
      vus: USERS,
      iterations: 1,
      maxDuration: `${SIGNUP_S + 180}s`, // sign-up + barrier + 3 min for the orders themselves
    },
  },
  setupTimeout: '1m',
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    flash_accepted: [`count<=${STOCK}`],
    flash_unexpected: ['count<1'],
    flash_retry_mismatch: ['count<1'],
    flash_signup_failed: ['count<1'],
    flash_late: ['count<1'],
    // Always true: k6 keeps a separate series for a tag only if a threshold names it. Without these, the order
    // latency is mixed with the sign-up requests in http_req_duration (found in the first VM run, 2026-12-04).
    [`http_req_duration{name:${ORDER}}`]: ['max>=0'],
    // Every shopper sent its order. Fails a run that stopped in setup (a 1542Z run "passed" with 0 orders).
    [`http_reqs{name:${ORDER}}`]: [`count>=${USERS}`],
    'flash_retry_after_error{status:202}': ['count>=0'], // always true: keeps the series for the summary
    [`http_req_duration{name:${RETRY}}`]: ['max>=0'],
  },
};

export function setup() {
  if (!PRODUCT_ID || !/^\d+$/.test(PRODUCT_ID)) {
    fail('PRODUCT_ID missing: run scripts/vm/flash-sale-seed.sh on the VM and pass -e PRODUCT_ID=<product_id>');
  }
  const health = http.get(`${BASE_URL}/actuator/health`);
  if (health.status !== 200) {
    fail(`gateway not healthy: HTTP ${health.status}`);
  }
  const product = http.get(`${BASE_URL}/api/products/${PRODUCT_ID}`, { tags: { name: 'setup product' } });
  if (product.status !== 200) {
    fail(`product ${PRODUCT_ID}: HTTP ${product.status}`);
  }
  const sku = String(product.json('sku'));
  const available = product.json('available');
  if (!sku.startsWith('FLASH-') || available !== STOCK) {
    fail(`product ${PRODUCT_ID} is ${sku} with ${available} units; expected a FLASH- product with ${STOCK} `
      + '(run flash-sale-seed.sh again, a used product has less stock)');
  }
  const run = crypto.randomUUID().slice(0, 8);
  const now = Date.now();
  console.log(`setup: ${sku} (${available} units), ${USERS} users sign up at ${SIGNUP_RATE}/s, `
    + `sale starts in ${SIGNUP_S} s`);
  return { run, password: `Lt-${crypto.randomUUID()}`, signupStart: now, startAt: now + SIGNUP_S * 1000 };
}

function orderRequest(token, key, name) {
  return http.post(`${BASE_URL}/api/orders`, JSON.stringify({ items: [{ productId: Number(PRODUCT_ID), quantity: 1 }] }), {
    headers: { ...JSON_HEADERS, Authorization: `Bearer ${token}`, 'Idempotency-Key': key },
    tags: { name },
  });
}

function code(res) {
  try {
    return res.json('code');
  } catch (e) {
    return undefined; // not JSON (timeout, proxy error page)
  }
}

export default function (data) {
  const vu = exec.vu.idInTest; // 1..USERS

  // 1. Sign-up, spread over the sign-up phase.
  sleep(Math.max(0, (data.signupStart + ((vu - 1) / SIGNUP_RATE) * 1000 - Date.now()) / 1000));
  const email = `fs-${data.run}-${vu}@example.com`;
  const body = JSON.stringify({ email, password: data.password });
  const registered = http.post(`${BASE_URL}/api/auth/register`, body,
    { headers: JSON_HEADERS, tags: { name: 'signup register' }, responseType: 'none' });
  const loggedIn = registered.status === 201
    ? http.post(`${BASE_URL}/api/auth/login`, body, { headers: JSON_HEADERS, tags: { name: 'signup login' } })
    : null;
  if (!loggedIn || loggedIn.status !== 200) {
    signupFailed.add(1);
    console.warn(`VU ${vu}: sign-up failed, register HTTP ${registered.status}`
      + (loggedIn ? `, login HTTP ${loggedIn.status}` : '') + ' (429 = limits not raised, runbook 16)');
    return;
  }
  const token = loggedIn.json('accessToken');

  // 2. Barrier: everybody sends at data.startAt.
  const wait = data.startAt - Date.now();
  if (wait < 0) {
    late.add(1);
  } else {
    sleep(wait / 1000);
  }
  const key = crypto.randomUUID();
  sendOffset.add(Date.now() - data.startAt);
  const first = orderRequest(token, key, ORDER);
  if (first.status === 202) {
    accepted.add(1);
  } else if (first.status === 409 && code(first) === 'OUT_OF_STOCK') {
    outOfStock.add(1);
  } else {
    unexpected.add(1);
    console.warn(`VU ${vu}: order HTTP ${first.status} ${String(first.body).slice(0, 200)}`);
  }
  check(first, { [`${ORDER}: 202 or 409 OUT_OF_STOCK`]: (r) => r.status === 202
    || (r.status === 409 && code(r) === 'OUT_OF_STOCK') });

  // 3. Every 10th shopper retries the same request.
  if (vu % RETRY_EVERY !== 0) {
    return;
  }
  const retry = orderRequest(token, key, RETRY);
  if (first.status === 202) {
    const replayed = retry.status === 202 && retry.headers['Idempotent-Replayed'] === 'true'
      && retry.json('id') === first.json('id');
    (replayed ? retryReplayed : retryMismatch).add(1);
    if (!replayed) {
      console.warn(`VU ${vu}: retry HTTP ${retry.status}, replayed header ${retry.headers['Idempotent-Replayed']}, `
        + `${String(retry.body).slice(0, 200)}`);
    }
    check(retry, { [`${RETRY}: same order replayed`]: () => replayed });
  } else if (first.status === 409) {
    retryAfter409.add(1);
  } else {
    retryAfterError.add(1, { status: String(retry.status) });
  }
}

function count(m, name) {
  return m[name] ? m[name].values.count : 0;
}

function ms(value) {
  return value === undefined ? '-' : `${Math.round(value)} ms`;
}

export function handleSummary(data) {
  const m = data.metrics;
  const trend = (name) => (m[name] ? m[name].values : {});
  const order = trend(`http_req_duration{name:${ORDER}}`);
  const offset = trend('flash_send_offset');
  const thresholdsFailed = Object.entries(m).filter(([, v]) => v.thresholds
    && Object.values(v.thresholds).some((t) => !t.ok)).map(([k]) => k);
  const text = [
    '',
    `Flash sale: ${USERS} users, stock ${STOCK}, sign-up ${SIGNUP_RATE}/s`,
    `  accepted (202)             ${count(m, 'flash_accepted')}  (must be <= ${STOCK})`,
    `  out of stock (409)         ${count(m, 'flash_out_of_stock')}`,
    `  unexpected answers         ${count(m, 'flash_unexpected')}  (5xx, timeouts, other 4xx: must be 0)`,
    `  retries replayed           ${count(m, 'flash_retry_replayed')}  mismatched ${count(m, 'flash_retry_mismatch')}`
      + `  after 409 ${count(m, 'flash_retry_after_409')}`,
    `  retries after an error     ${count(m, 'flash_retry_after_error')}`
      + `  (of which 202, a new order: ${count(m, 'flash_retry_after_error{status:202}')})`,
    `  sign-ups failed            ${count(m, 'flash_signup_failed')}   late at the barrier ${count(m, 'flash_late')}`,
    `  send spread after start    p50 ${ms(offset.med)}  p95 ${ms(offset['p(95)'])}  max ${ms(offset.max)}`,
    `  ${ORDER.padEnd(25)}  p50 ${ms(order.med)}  p95 ${ms(order['p(95)'])}  p99 ${ms(order['p(99)'])}`
      + `  max ${ms(order.max)}`,
    `  VUs                        ${m.vus_max ? m.vus_max.values.max : '-'}`,
    `  thresholds                 ${thresholdsFailed.length === 0 ? 'all passed' : 'FAILED: ' + thresholdsFailed.join(', ')}`,
    '  next: verify-invariants.sh on the VM (runbook 16)',
    '',
  ].join('\n');

  const stamp = `${new Date().toISOString().slice(0, 16).replace('T', '-').replace(':', '')}Z`; // UTC
  const result = {
    test: 'flash-sale',
    finishedAt: new Date().toISOString(),
    config: { users: USERS, stock: STOCK, signupRate: SIGNUP_RATE, retryEvery: RETRY_EVERY, productId: PRODUCT_ID },
    thresholdsFailed,
    metrics: data.metrics,
  };
  return {
    stdout: text,
    [`loadtest/results/${stamp}-flash-sale-${USERS}users.json`]: JSON.stringify(result, null, 2),
  };
}
