# StructShield ingest load test (k6)

`k6/ingest-load.js` posts transactions to `POST /api/transactions` at a constant arrival rate,
waits for the detector to drain the Kafka backlog, then computes end-to-end pipeline latency from
the backend's own Prometheus histogram.

## What is measured

| Metric | Source |
| --- | --- |
| HTTP p95 | k6 `http_req_duration{name:ingest}`: time for the API to validate the request and return 202. The Kafka publish is asynchronous, so this does not include detection |
| Pipeline p50/p95/p99 | `structshield_pipeline_latency_seconds`: Kafka record timestamp (set when the API published the event) until `TransactionConsumer` finished with it, including the PostgreSQL commit for flagged clusters. Includes time spent waiting in the Kafka backlog |
| Detection processing p95 | `structshield_detection_processing_seconds`: time inside the listener per event |
| Accepted / consumed | Deltas of `http_server_requests_seconds_count{uri="/api/transactions",status="202"}` and `structshield_transactions_processed_total` |
| Flags | Delta of `structshield_flags_raised_total` (flag events published) |

Percentiles come from the difference between bucket counts scraped before the run and after the
backlog drained, interpolated linearly within a bucket (like PromQL `histogram_quantile`), so they
are accurate to the bucket width rather than exact. The histogram's largest finite bucket is 120 s;
a percentile above that is reported as 120 000 ms and means "more than 120 s".

**Traffic.** In every block of 10 events, 4 are a structured burst (₹1,900 + ₹1,900 + ₹600 + ₹600
from one payer and device, a few milliseconds apart) and 6 are ordinary payments (₹50 to ₹1,499) from
fresh payers. Each burst becomes one cluster: it is created at the third payment (score 72.33, above
the 70 threshold) and updated at the fourth (score 90.00). Both steps publish a flag event, so
`flags` is about two per burst while the number of clusters is one per burst.

## Running

```powershell
docker compose up -d postgres redis kafka
cd backend
.\gradlew.bat bootRun
```

Wait for `http://localhost:8080/actuator/health` to report `UP`, **and** for the backend log to show
`structshield-detection-group: partitions assigned: [transactions-...]`. Health is `UP` before the
Kafka consumer group has rebalanced; after a restart the group first waits for the previous
instance's consumer to expire, which took 3 to 20 s on the test machine. Load sent before the
assignment sits unconsumed and shows up as a large p95/p99 even when the detector keeps up.

Measurements are also only comparable on a quiet machine: run on mains power, keep other heavy
programs closed, and discard a run if the ingest HTTP p95 rises above 10 ms or k6 reports dropped
iterations above 1%. HTTP ingestion does not depend on the detector, so either sign means the host
was busy.

Then, from the repository root:

```powershell
k6 run --summary-export loadtest/results/run-200rps.json loadtest/k6/ingest-load.js
```

```powershell
k6 run -e RATE=20 --summary-export loadtest/results/run-20rps.json loadtest/k6/ingest-load.js
```

Options (`-e NAME=value`): `BASE_URL` (default `http://localhost:8080`), `RATE` (events/s,
default 200), `DURATION` (default `60s`), `DRAIN_TIMEOUT_S` (default 300), `BURST_EVERY` (default 10).

The script logs one `STRUCTSHIELD_RESULT {...}` line and adds `pipeline_latency_p50_ms`,
`pipeline_latency_p95_ms`, `pipeline_latency_p99_ms`, `detection_processing_p95_ms`,
`events_accepted`, `events_consumed`, `flags_raised`, `backlog_drained` and
`drain_seconds_after_load` to the summary export.

The measured results are in the main README (section 12.1). The raw k6 output and summary exports
are in `results/`:

- `run-*.json` / `run-*.txt`: the first runs on the unmodified code (superseded, see the README).
- `<config>-<rate>rps.json` / `.txt`: the controlled throughput-optimisation series, one fresh backend
  per file. `<config>` is `baseline` (unmodified code), `lua` (Lua window update), `conc` (Lua plus one
  consumer thread per partition) or `all` (those plus the persistence query changes).
