// Baseline load test (step 4.3, decision 016): a realistic mix at a fixed request rate, held for 5 minutes, against
// the live system. Run it from the laptop, never on the VM (the VM must spend its CPU on the system under test).
// Before/after checklist (raise the login limit, sampling 0.1, seed): docs/deploy/oracle-vm.md section 15.
//
//   k6 run -e BASE_URL=https://<your-domain> -e RPS=100 loadtest/baseline.js            (PowerShell, repo root)
//
// Options (-e NAME=value): RPS (target requests per second, default 50), USERS (default 200), RAMP (default 1m),
// HOLD (default 5m), MAX_VUS (default 400), ORDER_PRODUCT_ID (failure drills, step 5.2: every order buys this one
// product instead of a random LOAD- product, so verify-invariants.sh can check its stock exactly; unset = unchanged).
//
// setup(): registers USERS new users (random password per run) and logs them in, and picks product ids of the seeded
// LOAD- products (scripts/vm/loadtest-seed.sh). Every request then carries a user's token, so the gateway's rate
// limits count per user, as for real shoppers; only login + register need the raised limits (all from one IP).
// Mix per iteration: 80 % GET /api/products (random page), 10 % GET /api/products/{id}, 10 % POST /api/orders
// (1 unit of a LOAD- product, new Idempotency-Key).
//
// Result: a summary on screen and loadtest/results/<date>-baseline-<rps>rps.json (no URL or secrets in it).
// "Achieved RPS" counts the HOLD phase only. dropped_iterations > 0 = k6 had no free VU for a planned request:
// either the system got slow (VUs stuck waiting) or the laptop can't keep up; both make the run invalid as a
// baseline. Check the laptop's CPU in Task Manager during the run.
import http from 'k6/http';
import exec from 'k6/execution';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');
const RPS = Number(__ENV.RPS || 50);
const USERS = Number(__ENV.USERS || 200);
const RAMP = __ENV.RAMP || '1m';
const HOLD = __ENV.HOLD || '5m';
const MAX_VUS = Number(__ENV.MAX_VUS || 400);
const ORDER_PRODUCT_ID = __ENV.ORDER_PRODUCT_ID ? Number(__ENV.ORDER_PRODUCT_ID) : null;
const JSON_HEADERS = { 'Content-Type': 'application/json' };

const LIST = 'GET /api/products';
const DETAIL = 'GET /api/products/{id}';
const ORDER = 'POST /api/orders';

// Requests made during the HOLD phase, for the achieved rate (http_reqs also counts setup and the ramp).
const holdRequests = new Counter('hold_requests');

export const options = {
  scenarios: {
    baseline: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: Math.min(MAX_VUS, Math.max(20, RPS)),
      maxVUs: MAX_VUS,
      stages: [
        { target: RPS, duration: RAMP }, // ramp up, so connection pools and JIT warm up first
        { target: RPS, duration: HOLD }, // the measured part
      ],
    },
  },
  setupTimeout: '5m',
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  // Only the scenario's requests count (scenario:baseline), not setup's registrations and logins. One threshold per
  // request type, so a slow POST /api/orders (10 %) can't hide behind fast product reads (80 %).
  thresholds: {
    'http_req_failed{scenario:baseline}': ['rate<0.01'],
    'http_req_duration{scenario:baseline}': ['p(95)<500'],
    [`http_req_duration{name:${LIST}}`]: ['p(95)<500'],
    [`http_req_duration{name:${DETAIL}}`]: ['p(95)<500'],
    [`http_req_duration{name:${ORDER}}`]: ['p(95)<500'],
    [`http_req_failed{name:${LIST}}`]: ['rate<0.01'],
    [`http_req_failed{name:${DETAIL}}`]: ['rate<0.01'],
    [`http_req_failed{name:${ORDER}}`]: ['rate<0.01'],
  },
};

function uuid() {
  return crypto.randomUUID();
}

function post(path, body, token, name) {
  const headers = token ? { ...JSON_HEADERS, Authorization: `Bearer ${token}` } : JSON_HEADERS;
  return http.post(`${BASE_URL}${path}`, JSON.stringify(body), { headers, tags: { name } });
}

export function setup() {
  const health = http.get(`${BASE_URL}/actuator/health`);
  if (health.status !== 200) {
    fail(`gateway not healthy: HTTP ${health.status}`);
  }

  // Users: new ones every run, so no state is shared between runs. 20 at a time.
  const run = uuid().slice(0, 8);
  const password = `Lt-${uuid()}`;
  const emails = Array.from({ length: USERS }, (_, i) => `lt-${run}-${i}@example.com`);
  const tokens = [];
  for (let i = 0; i < emails.length; i += 20) {
    const chunk = emails.slice(i, i + 20);
    const registered = http.batch(chunk.map((email) => ['POST', `${BASE_URL}/api/auth/register`,
      JSON.stringify({ email, password }), { headers: JSON_HEADERS, tags: { name: 'setup register' } }]));
    registered.forEach((r) => {
      if (r.status !== 201) {
        fail(`register: HTTP ${r.status} (429 = register limit not raised, runbook 15) ${String(r.body).slice(0, 200)}`);
      }
    });
    const loggedIn = http.batch(chunk.map((email) => ['POST', `${BASE_URL}/api/auth/login`,
      JSON.stringify({ email, password }), { headers: JSON_HEADERS, tags: { name: 'setup login' } }]));
    loggedIn.forEach((r) => {
      if (r.status !== 200) {
        fail(`login: HTTP ${r.status} (429 = login limit not raised, runbook 15) ${String(r.body).slice(0, 200)}`);
      }
      tokens.push(r.json('accessToken'));
    });
  }

  // Products: the seeded LOAD- ones (1 000 000 units each), newest first. Others (e2e: 10 units) would run out.
  const productIds = [];
  for (let page = 0; page < 5; page++) {
    const res = http.get(`${BASE_URL}/api/products?page=${page}&size=100&sort=id,desc`,
      { tags: { name: 'setup products' } });
    if (res.status !== 200) {
      fail(`product list: HTTP ${res.status}`);
    }
    res.json('content').filter((p) => String(p.sku).startsWith('LOAD-')).forEach((p) => productIds.push(p.id));
  }
  if (productIds.length < 100) {
    fail(`only ${productIds.length} LOAD- products found: run scripts/vm/loadtest-seed.sh on the VM first`);
  }
  if (ORDER_PRODUCT_ID !== null) {
    const drill = http.get(`${BASE_URL}/api/products/${ORDER_PRODUCT_ID}`, { tags: { name: 'setup products' } });
    if (drill.status !== 200 || !String(drill.json('sku')).startsWith('FLASH-')) {
      fail(`ORDER_PRODUCT_ID ${ORDER_PRODUCT_ID}: HTTP ${drill.status}; expected a FLASH- product from `
        + 'STOCK=100000 bash scripts/vm/flash-sale-seed.sh');
    }
    console.log(`setup: every order buys product ${ORDER_PRODUCT_ID} (${drill.json('sku')}, ${drill.json('available')} units)`);
  }
  const first = http.get(`${BASE_URL}/api/products?size=20`, { tags: { name: 'setup products' } });
  const totalPages = first.json('totalPages');

  console.log(`setup: ${tokens.length} users logged in, ${productIds.length} LOAD- product ids, ${totalPages} pages`);
  return { tokens, productIds, totalPages, rampSeconds: seconds(RAMP), holdSeconds: seconds(HOLD) };
}

export default function (data) {
  const token = data.tokens[exec.scenario.iterationInTest % data.tokens.length];
  const auth = { Authorization: `Bearer ${token}` };
  const pick = Math.random();
  let res;
  if (pick < 0.8) {
    const page = Math.floor(Math.random() * data.totalPages);
    res = http.get(`${BASE_URL}/api/products?page=${page}&size=20`, { headers: auth, tags: { name: LIST } });
    check(res, { [`${LIST}: 200`]: (r) => r.status === 200 });
  } else if (pick < 0.9) {
    const id = data.productIds[Math.floor(Math.random() * data.productIds.length)];
    res = http.get(`${BASE_URL}/api/products/${id}`, { headers: auth, tags: { name: DETAIL } });
    check(res, { [`${DETAIL}: 200`]: (r) => r.status === 200 });
  } else {
    const id = ORDER_PRODUCT_ID !== null ? ORDER_PRODUCT_ID
      : data.productIds[Math.floor(Math.random() * data.productIds.length)];
    res = http.post(`${BASE_URL}/api/orders`, JSON.stringify({ items: [{ productId: id, quantity: 1 }] }), {
      headers: { ...JSON_HEADERS, ...auth, 'Idempotency-Key': uuid() },
      tags: { name: ORDER },
    });
    check(res, { [`${ORDER}: 202`]: (r) => r.status === 202 });
  }
  const elapsed = (Date.now() - exec.scenario.startTime) / 1000;
  if (elapsed >= data.rampSeconds) {
    holdRequests.add(1);
  }
}

// "90s", "5m", "1m30s" -> seconds.
function seconds(duration) {
  let total = 0;
  for (const [, value, unit] of String(duration).matchAll(/(\d+)(h|m|s)/g)) {
    total += Number(value) * { h: 3600, m: 60, s: 1 }[unit];
  }
  return total;
}

function ms(value) {
  return value === undefined ? '-' : `${Math.round(value)} ms`;
}

export function handleSummary(data) {
  const m = data.metrics;
  const hold = seconds(HOLD);
  const row = (label, durationKey, failedKey, countKey) => {
    const d = m[durationKey] ? m[durationKey].values : {};
    const f = m[failedKey] ? m[failedKey].values : {};
    const count = m[countKey] ? m[countKey].values.count : undefined;
    return `  ${label.padEnd(26)} p50 ${ms(d.med).padStart(8)}  p95 ${ms(d['p(95)']).padStart(8)}`
      + `  p99 ${ms(d['p(99)']).padStart(8)}  errors ${f.rate === undefined ? '-' : (f.rate * 100).toFixed(2) + ' %'}`
      + (count === undefined ? '' : `  (${count} requests)`);
  };
  const achieved = m.hold_requests ? m.hold_requests.values.count / hold : 0;
  const thresholdsFailed = Object.entries(m).filter(([, v]) => v.thresholds
    && Object.values(v.thresholds).some((t) => !t.ok)).map(([k]) => k);
  const text = [
    '',
    `Baseline: target ${RPS} RPS, ${USERS} users, ramp ${RAMP}, hold ${HOLD}`,
    `  achieved (hold phase)      ${achieved.toFixed(1)} RPS`,
    `  dropped iterations         ${m.dropped_iterations ? m.dropped_iterations.values.count : 0}`
      + '  (> 0: the run is not a valid baseline, see the header of this script)',
    `  VUs allocated              ${m.vus_max ? m.vus_max.values.max : '-'}`,
    row('all (scenario)', 'http_req_duration{scenario:baseline}', 'http_req_failed{scenario:baseline}'),
    row(LIST, `http_req_duration{name:${LIST}}`, `http_req_failed{name:${LIST}}`),
    row(DETAIL, `http_req_duration{name:${DETAIL}}`, `http_req_failed{name:${DETAIL}}`),
    row(ORDER, `http_req_duration{name:${ORDER}}`, `http_req_failed{name:${ORDER}}`),
    `  thresholds                 ${thresholdsFailed.length === 0 ? 'all passed' : 'FAILED: ' + thresholdsFailed.join(', ')}`,
    '',
  ].join('\n');

  const stamp = `${new Date().toISOString().slice(0, 16).replace('T', '-').replace(':', '')}Z`; // UTC
  const result = {
    test: 'baseline',
    finishedAt: new Date().toISOString(),
    config: { targetRps: RPS, users: USERS, ramp: RAMP, hold: HOLD, maxVus: MAX_VUS, orderProductId: ORDER_PRODUCT_ID },
    achievedRps: Number(achieved.toFixed(2)),
    thresholdsFailed,
    metrics: data.metrics,
  };
  return {
    stdout: text,
    [`loadtest/results/${stamp}-baseline-${RPS}rps.json`]: JSON.stringify(result, null, 2),
  };
}
