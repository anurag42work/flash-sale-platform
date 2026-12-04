// Volume test (step 5.1): the baseline mix (80 % product list, 10 % detail, 10 % orders) at a constant rate for long
// enough to pass 100 000 requests, against the live system. Shows the sustainable rate from Day 4 (200 RPS) holds
// for 10 minutes, not just 5. Run it from the laptop, never on the VM. Steps: docs/deploy/oracle-vm.md section 16.
//
//   k6 run -e BASE_URL=https://<your-domain> -e RPS=200 loadtest/volume.js      (PowerShell, repo root)
//
// Options (-e NAME=value): RPS (default 200), DURATION (default 10m: 200 x 600 s = 120 000 planned requests),
// USERS (default 200), MAX_VUS (default 400), MIN_REQUESTS (default 100000).
//
// setup() and the request mix come from baseline.js (imported, not copied: same users, products and requests as the
// Day 4 rows in docs/performance.md). Only the executor differs: constant-arrival-rate from the first second, no ramp,
// so run it on warm JVMs (not as the first run after a deploy: runbook 15 step 6).
//
// Pass/fail: >= MIN_REQUESTS requests in the scenario, error rate < 1 %, p95 < 500 ms, and dropped_iterations 0
// (printed: > 0 = k6 had no free VU, the run is not valid). Invariants afterwards: scripts/vm/verify-invariants.sh.
// Result: a summary on screen and loadtest/results/<date>-volume-<rps>rps.json (no URL or secrets in it).
import mix, { setup as baselineSetup } from './baseline.js';

const RPS = Number(__ENV.RPS || 200);
const DURATION = __ENV.DURATION || '10m';
const USERS = Number(__ENV.USERS || 200);
const MAX_VUS = Number(__ENV.MAX_VUS || 400);
const MIN_REQUESTS = Number(__ENV.MIN_REQUESTS || 100000);

const LIST = 'GET /api/products';
const DETAIL = 'GET /api/products/{id}';
const ORDER = 'POST /api/orders';

export const options = {
  scenarios: {
    volume: {
      executor: 'constant-arrival-rate',
      rate: RPS,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.min(MAX_VUS, Math.max(20, RPS)),
      maxVUs: MAX_VUS,
    },
  },
  setupTimeout: '5m',
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_reqs{scenario:volume}': [`count>=${MIN_REQUESTS}`],
    'http_req_failed{scenario:volume}': ['rate<0.01'],
    'http_req_duration{scenario:volume}': ['p(95)<500'],
    [`http_req_duration{name:${LIST}}`]: ['p(95)<500'],
    [`http_req_duration{name:${DETAIL}}`]: ['p(95)<500'],
    [`http_req_duration{name:${ORDER}}`]: ['p(95)<500'],
    [`http_req_failed{name:${ORDER}}`]: ['rate<0.01'],
  },
};

export function setup() {
  return baselineSetup();
}

export default function (data) {
  mix(data);
}

// "90s", "10m", "1h" -> seconds (same as baseline.js).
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
  const requests = m['http_reqs{scenario:volume}'] ? m['http_reqs{scenario:volume}'].values.count : 0;
  const row = (label, durationKey, failedKey) => {
    const d = m[durationKey] ? m[durationKey].values : {};
    const f = m[failedKey] ? m[failedKey].values : {};
    return `  ${label.padEnd(26)} p50 ${ms(d.med).padStart(8)}  p95 ${ms(d['p(95)']).padStart(8)}`
      + `  p99 ${ms(d['p(99)']).padStart(8)}  errors ${f.rate === undefined ? '-' : (f.rate * 100).toFixed(2) + ' %'}`;
  };
  const failedRate = m['http_req_failed{scenario:volume}'] ? m['http_req_failed{scenario:volume}'].values : {};
  const failedCount = failedRate.passes === undefined ? '-' : failedRate.passes; // passes = requests that failed
  const thresholdsFailed = Object.entries(m).filter(([, v]) => v.thresholds
    && Object.values(v.thresholds).some((t) => !t.ok)).map(([k]) => k);
  const text = [
    '',
    `Volume: target ${RPS} RPS for ${DURATION}, ${USERS} users`,
    `  requests (scenario)        ${requests}  (must be >= ${MIN_REQUESTS}), failed ${failedCount}`,
    `  achieved                   ${(requests / seconds(DURATION)).toFixed(1)} RPS`,
    `  dropped iterations         ${m.dropped_iterations ? m.dropped_iterations.values.count : 0}`
      + '  (> 0: the run is not valid, see baseline.js)',
    `  VUs allocated              ${m.vus_max ? m.vus_max.values.max : '-'}`,
    row('all (scenario)', 'http_req_duration{scenario:volume}', 'http_req_failed{scenario:volume}'),
    row(LIST, `http_req_duration{name:${LIST}}`, `http_req_failed{name:${LIST}}`),
    row(DETAIL, `http_req_duration{name:${DETAIL}}`, `http_req_failed{name:${DETAIL}}`),
    row(ORDER, `http_req_duration{name:${ORDER}}`, `http_req_failed{name:${ORDER}}`),
    `  thresholds                 ${thresholdsFailed.length === 0 ? 'all passed' : 'FAILED: ' + thresholdsFailed.join(', ')}`,
    '  next: verify-invariants.sh on the VM (runbook 16)',
    '',
  ].join('\n');

  const stamp = `${new Date().toISOString().slice(0, 16).replace('T', '-').replace(':', '')}Z`; // UTC
  const result = {
    test: 'volume',
    finishedAt: new Date().toISOString(),
    config: { targetRps: RPS, duration: DURATION, users: USERS, maxVus: MAX_VUS, minRequests: MIN_REQUESTS },
    requests,
    thresholdsFailed,
    metrics: data.metrics,
  };
  return {
    stdout: text,
    [`loadtest/results/${stamp}-volume-${RPS}rps.json`]: JSON.stringify(result, null, 2),
  };
}
