// Order-list load test (incident 006, N+1): only GET /api/orders?size=20, the endpoint the baseline mix doesn't call.
// Run it before and after the fix, same RPS, from the laptop (docs/deploy/oracle-vm.md section 15: the same
// before/after steps as the baseline, with this script name).
//
//   k6 run -e BASE_URL=https://<your-domain> -e RPS=50 loadtest/order-list.js            (PowerShell, repo root)
//
// Options (-e NAME=value): RPS (default 50), USERS (default 50), ORDERS (orders per user, default 20), RAMP (default
// 1m), HOLD (default 3m), MAX_VUS (default 400).
//
// setup(): registers + logs in USERS new users, then each user places ORDERS orders of 2 LOAD- products (seed first:
// scripts/vm/loadtest-seed.sh). The order-create limit is 2/s per user (burst 5), so the orders go out in rounds of
// one order per user, 0.6 s apart. Then every iteration lists the first page (20 orders) of a random user.
// Result: summary on screen + loadtest/results/<UTC date-time>-order-list-<rps>rps.json.
import http from 'k6/http';
import exec from 'k6/execution';
import { check, fail, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');
const RPS = Number(__ENV.RPS || 50);
const USERS = Number(__ENV.USERS || 50);
const ORDERS = Number(__ENV.ORDERS || 20);
const RAMP = __ENV.RAMP || '1m';
const HOLD = __ENV.HOLD || '3m';
const MAX_VUS = Number(__ENV.MAX_VUS || 400);
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const LIST = 'GET /api/orders';

const holdRequests = new Counter('hold_requests');

export const options = {
  scenarios: {
    orderList: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: Math.min(MAX_VUS, Math.max(20, RPS)),
      maxVUs: MAX_VUS,
      stages: [
        { target: RPS, duration: RAMP },
        { target: RPS, duration: HOLD },
      ],
    },
  },
  setupTimeout: '10m',
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    [`http_req_duration{name:${LIST}}`]: ['p(95)<500'],
    [`http_req_failed{name:${LIST}}`]: ['rate<0.01'],
  },
};

function seconds(duration) {
  let total = 0;
  for (const [, value, unit] of String(duration).matchAll(/(\d+)(h|m|s)/g)) {
    total += Number(value) * { h: 3600, m: 60, s: 1 }[unit];
  }
  return total;
}

export function setup() {
  if (http.get(`${BASE_URL}/actuator/health`).status !== 200) {
    fail('gateway not healthy');
  }
  const run = crypto.randomUUID().slice(0, 8);
  const password = `Lt-${crypto.randomUUID()}`;
  const emails = Array.from({ length: USERS }, (_, i) => `ol-${run}-${i}@example.com`);
  const tokens = [];
  for (let i = 0; i < emails.length; i += 20) {
    const chunk = emails.slice(i, i + 20);
    http.batch(chunk.map((email) => ['POST', `${BASE_URL}/api/auth/register`, JSON.stringify({ email, password }),
      { headers: JSON_HEADERS, tags: { name: 'setup register' } }])).forEach((r) => {
      if (r.status !== 201) {
        fail(`register: HTTP ${r.status} (429 = register limit not raised, runbook 15)`);
      }
    });
    http.batch(chunk.map((email) => ['POST', `${BASE_URL}/api/auth/login`, JSON.stringify({ email, password }),
      { headers: JSON_HEADERS, tags: { name: 'setup login' } }])).forEach((r) => {
      if (r.status !== 200) {
        fail(`login: HTTP ${r.status} (429 = login limit not raised, runbook 15)`);
      }
      tokens.push(r.json('accessToken'));
    });
  }

  const products = http.get(`${BASE_URL}/api/products?size=100&sort=id,desc`, { tags: { name: 'setup products' } })
    .json('content').filter((p) => String(p.sku).startsWith('LOAD-')).map((p) => p.id);
  if (products.length < 10) {
    fail(`only ${products.length} LOAD- products: run scripts/vm/loadtest-seed.sh on the VM first`);
  }

  // One order per user per round, 0.6 s between rounds: stays under the per-user limit of 2 per second.
  for (let round = 0; round < ORDERS; round++) {
    const responses = http.batch(tokens.map((token, u) => ['POST', `${BASE_URL}/api/orders`,
      JSON.stringify({ items: [
        { productId: products[(round * 2 + u) % products.length], quantity: 1 },
        { productId: products[(round * 2 + u + 1) % products.length], quantity: 1 },
      ] }),
      { headers: { ...JSON_HEADERS, Authorization: `Bearer ${token}`, 'Idempotency-Key': crypto.randomUUID() },
        tags: { name: 'setup orders' } }]));
    const bad = responses.filter((r) => r.status !== 202);
    if (bad.length > 0) {
      fail(`setup order round ${round}: ${bad.length} not accepted, first HTTP ${bad[0].status}`);
    }
    sleep(0.6);
  }
  console.log(`setup: ${tokens.length} users with ${ORDERS} orders each`);
  return { tokens, rampSeconds: seconds(RAMP) };
}

export default function (data) {
  const token = data.tokens[exec.scenario.iterationInTest % data.tokens.length];
  const res = http.get(`${BASE_URL}/api/orders?size=20`,
    { headers: { Authorization: `Bearer ${token}` }, tags: { name: LIST } });
  check(res, { [`${LIST}: 200 with 20 orders`]: (r) => r.status === 200 && r.json('content').length === 20 });
  if ((Date.now() - exec.scenario.startTime) / 1000 >= data.rampSeconds) {
    holdRequests.add(1);
  }
}

function ms(value) {
  return value === undefined ? '-' : `${Math.round(value)} ms`;
}

export function handleSummary(data) {
  const m = data.metrics;
  const d = m[`http_req_duration{name:${LIST}}`] ? m[`http_req_duration{name:${LIST}}`].values : {};
  const f = m[`http_req_failed{name:${LIST}}`] ? m[`http_req_failed{name:${LIST}}`].values : {};
  const achieved = m.hold_requests ? m.hold_requests.values.count / seconds(HOLD) : 0;
  const thresholdsFailed = Object.entries(m).filter(([, v]) => v.thresholds
    && Object.values(v.thresholds).some((t) => !t.ok)).map(([k]) => k);
  const text = [
    '',
    `Order list: target ${RPS} RPS, ${USERS} users x ${ORDERS} orders, ramp ${RAMP}, hold ${HOLD}`,
    `  achieved (hold phase)      ${achieved.toFixed(1)} RPS`,
    `  dropped iterations         ${m.dropped_iterations ? m.dropped_iterations.values.count : 0}`,
    `  ${LIST.padEnd(26)} p50 ${ms(d.med).padStart(8)}  p95 ${ms(d['p(95)']).padStart(8)}  p99 ${ms(d['p(99)']).padStart(8)}`
      + `  errors ${f.rate === undefined ? '-' : (f.rate * 100).toFixed(2) + ' %'}`,
    `  checks (200 + 20 orders)   ${m.checks ? (m.checks.values.rate * 100).toFixed(2) + ' %' : '-'}`,
    `  thresholds                 ${thresholdsFailed.length === 0 ? 'all passed' : 'FAILED: ' + thresholdsFailed.join(', ')}`,
    '',
  ].join('\n');
  const stamp = `${new Date().toISOString().slice(0, 16).replace('T', '-').replace(':', '')}Z`; // UTC
  return {
    stdout: text,
    [`loadtest/results/${stamp}-order-list-${RPS}rps.json`]: JSON.stringify({
      test: 'order-list', finishedAt: new Date().toISOString(),
      config: { targetRps: RPS, users: USERS, ordersPerUser: ORDERS, ramp: RAMP, hold: HOLD, maxVus: MAX_VUS },
      achievedRps: Number(achieved.toFixed(2)), thresholdsFailed, metrics: data.metrics,
    }, null, 2),
  };
}
