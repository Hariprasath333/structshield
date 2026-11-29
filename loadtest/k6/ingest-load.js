// StructShield ingest load test.
//
// Sends payment events to POST /api/transactions at a constant arrival rate, then waits for the
// detector to drain the Kafka backlog and derives end-to-end pipeline latency percentiles from the
// structshield_pipeline_latency_seconds histogram at /actuator/prometheus (bucket deltas between a
// snapshot taken before the run and one taken after the backlog has drained).
//
//   k6 run --summary-export loadtest/results/run-200rps.json loadtest/k6/ingest-load.js
//   k6 run -e RATE=400 --summary-export loadtest/results/run-400rps.json loadtest/k6/ingest-load.js
//
// Environment: BASE_URL (http://localhost:8080), RATE (200 events/s), DURATION (60s),
// DRAIN_TIMEOUT_S (300), BURST_EVERY (10: one 4-payment structured burst per 10 events).
// POST /api/transactions is public (simulated gateway ingestion), so no login is needed.
import http from 'k6/http';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Gauge } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const RATE = parseInt(__ENV.RATE || '200', 10);
const DURATION = __ENV.DURATION || '60s';
const DRAIN_TIMEOUT_S = parseInt(__ENV.DRAIN_TIMEOUT_S || '300', 10);
const BURST_EVERY = parseInt(__ENV.BURST_EVERY || '10', 10);
const BURST_AMOUNTS = ['1900.00', '1900.00', '600.00', '600.00']; // Rs. 5,000 split four ways
const MERCHANTS = 20;

export const options = {
  scenarios: {
    ingest: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.max(20, Math.ceil(RATE / 4)),
      maxVUs: Math.max(100, RATE * 2),
    },
  },
  setupTimeout: '60s',
  teardownTimeout: `${DRAIN_TIMEOUT_S + 60}s`,
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{name:ingest}': ['p(95)<500'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const pipelineP50 = new Gauge('pipeline_latency_p50_ms');
const pipelineP95 = new Gauge('pipeline_latency_p95_ms');
const pipelineP99 = new Gauge('pipeline_latency_p99_ms');
const processingP95 = new Gauge('detection_processing_p95_ms');
const accepted = new Gauge('events_accepted');
const consumed = new Gauge('events_consumed');
const flags = new Gauge('flags_raised');
const drained = new Gauge('backlog_drained');
const drainSeconds = new Gauge('drain_seconds_after_load');

// ---------- Prometheus text parsing ----------

// Parses "name{labels} value" lines into { name: [{ labels: {..}, value }] }. Skips # comments.
export function parsePrometheus(text) {
  const series = {};
  for (const raw of text.split('\n')) {
    const line = raw.trim();
    if (line === '' || line.startsWith('#')) continue;
    const m = line.match(/^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{(.*)\})?\s+(\S+)(\s+\d+)?$/);
    if (!m) continue;
    const labels = {};
    if (m[3]) {
      const re = /([a-zA-Z_][a-zA-Z0-9_]*)="((?:[^"\\]|\\.)*)"/g;
      let l;
      while ((l = re.exec(m[3])) !== null) labels[l[1]] = l[2];
    }
    const value = m[4] === '+Inf' ? Infinity : m[4] === '-Inf' ? -Infinity : parseFloat(m[4]);
    (series[m[1]] = series[m[1]] || []).push({ labels, value });
  }
  return series;
}

function sum(series, name, filter) {
  return (series[name] || []).filter((s) => !filter || filter(s.labels)).reduce((a, s) => a + s.value, 0);
}

// Cumulative bucket counts keyed by upper bound (number, Infinity for +Inf).
function buckets(series, base) {
  const out = new Map();
  for (const s of series[`${base}_bucket`] || []) {
    const le = s.labels.le === '+Inf' ? Infinity : parseFloat(s.labels.le);
    out.set(le, (out.get(le) || 0) + s.value);
  }
  return out;
}

// Quantile from the delta of two cumulative histograms, interpolating linearly inside the bucket
// (the same approach as PromQL histogram_quantile). Returns seconds.
export function quantileFromDelta(before, after, q) {
  const bounds = [...after.keys()].sort((a, b) => a - b);
  const delta = bounds.map((le) => ({ le, count: after.get(le) - (before.get(le) || 0) }));
  const total = delta.length ? delta[delta.length - 1].count : 0;
  if (total <= 0) return NaN;
  const rank = q * total;
  let prevLe = 0;
  let prevCount = 0;
  for (const { le, count } of delta) {
    if (count >= rank) {
      if (le === Infinity) return prevLe; // above the largest finite bucket: report its bound
      const inBucket = count - prevCount;
      return inBucket <= 0 ? le : prevLe + (le - prevLe) * ((rank - prevCount) / inBucket);
    }
    prevLe = le;
    prevCount = count;
  }
  return prevLe;
}

function scrape() {
  const res = http.get(`${BASE_URL}/actuator/prometheus`, { tags: { name: 'scrape' } });
  if (res.status !== 200) throw new Error(`prometheus scrape failed: HTTP ${res.status}`);
  const s = parsePrometheus(res.body);
  return {
    latency: buckets(s, 'structshield_pipeline_latency_seconds'),
    processing: buckets(s, 'structshield_detection_processing_seconds'),
    processed: sum(s, 'structshield_transactions_processed_total'),
    flags: sum(s, 'structshield_flags_raised_total'),
    accepted: sum(s, 'http_server_requests_seconds_count',
      (l) => l.uri === '/api/transactions' && l.method === 'POST' && l.status === '202'),
    hasLatencyHistogram: (s.structshield_pipeline_latency_seconds_bucket || []).length > 0,
  };
}

// Maps cannot cross the setup -> VU/teardown boundary (data is JSON), so serialise them.
const toPairs = (m) => [...m.entries()].map(([k, v]) => [k === Infinity ? '+Inf' : k, v]);
const fromPairs = (p) => new Map(p.map(([k, v]) => [k === '+Inf' ? Infinity : k, v]));

// ---------- lifecycle ----------

export function setup() {
  const before = scrape();
  if (!before.hasLatencyHistogram) {
    throw new Error('structshield_pipeline_latency_seconds_bucket missing from /actuator/prometheus');
  }
  return {
    runId: `${Date.now().toString(36)}`,
    before: { ...before, latency: toPairs(before.latency), processing: toPairs(before.processing) },
  };
}

export default function (data) {
  const i = exec.scenario.iterationInTest;
  const block = Math.floor(i / BURST_EVERY);
  const slot = i % BURST_EVERY;
  let payer;
  let amount;
  let device;
  if (slot < BURST_AMOUNTS.length) {
    // Structured burst: four payments from one payer and device, arriving within milliseconds.
    payer = `burst-${data.runId}-${block}@okload`;
    amount = BURST_AMOUNTS[slot];
    device = `dev-burst-${data.runId}-${block}`;
  } else {
    // Normal traffic: a fresh payer each time, ordinary amounts.
    payer = `user-${data.runId}-${i}@okload`;
    amount = (50 + Math.floor(Math.random() * 1450)).toFixed(2);
    device = `dev-${data.runId}-${i}`;
  }
  const event = {
    merchantUpiId: `shop-${block % MERCHANTS}@okload`,
    payerUpiHandle: payer,
    amount,
    deviceHash: device,
    occurredAt: new Date().toISOString(),
  };
  const res = http.post(`${BASE_URL}/api/transactions`, JSON.stringify(event), {
    headers: { 'Content-Type': 'application/json' },
    tags: { name: 'ingest' },
  });
  check(res, { 'ingest accepted (202)': (r) => r.status === 202 });
}

export function teardown(data) {
  const before = { ...data.before, latency: fromPairs(data.before.latency), processing: fromPairs(data.before.processing) };
  const started = Date.now();
  let after = scrape();
  // Wait until every accepted event has been processed (backlog drained) or the timeout passes.
  while (after.processed - before.processed < after.accepted - before.accepted
         && (Date.now() - started) / 1000 < DRAIN_TIMEOUT_S) {
    sleep(1);
    after = scrape();
  }
  const acceptedCount = after.accepted - before.accepted;
  const consumedCount = after.processed - before.processed;
  const isDrained = consumedCount >= acceptedCount;
  const ms = (q, a, b) => quantileFromDelta(b, a, q) * 1000;
  const result = {
    rate: RATE,
    accepted: acceptedCount,
    consumed: consumedCount,
    flags: after.flags - before.flags,
    drained: isDrained,
    drainSeconds: (Date.now() - started) / 1000,
    pipelineP50ms: ms(0.5, after.latency, before.latency),
    pipelineP95ms: ms(0.95, after.latency, before.latency),
    pipelineP99ms: ms(0.99, after.latency, before.latency),
    processingP95ms: ms(0.95, after.processing, before.processing),
  };
  pipelineP50.add(result.pipelineP50ms);
  pipelineP95.add(result.pipelineP95ms);
  pipelineP99.add(result.pipelineP99ms);
  processingP95.add(result.processingP95ms);
  accepted.add(acceptedCount);
  consumed.add(consumedCount);
  flags.add(result.flags);
  drained.add(isDrained ? 1 : 0);
  drainSeconds.add(result.drainSeconds);
  console.log(`STRUCTSHIELD_RESULT ${JSON.stringify(result)}`);
}
