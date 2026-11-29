# StructShield

[![Backend CI](https://github.com/Hariprasath333/structshield/actions/workflows/backend-ci.yml/badge.svg)](https://github.com/Hariprasath333/structshield/actions/workflows/backend-ci.yml)
[![Frontend CI](https://github.com/Hariprasath333/structshield/actions/workflows/frontend-ci.yml/badge.svg)](https://github.com/Hariprasath333/structshield/actions/workflows/frontend-ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

> **UPI Transaction Structuring & Split-Payment Fraud Detector**  
> *A high-throughput, event-driven detection platform for real-time identification, explainable risk scoring, and compliance review of artificial split payments.*

---

## 1. Project Overview
**StructShield** is an engineering proof-of-concept demonstrating how modern payment aggregators, acquiring banks, and fraud operations can detect **transaction structuring** (smurfing) in UPI Person-to-Merchant (P2M) flows.

> [!NOTE]
> **Domain Disclaimer**: StructShield is a proof-of-concept engineering demonstration and is neither official banking infrastructure nor endorsed by NPCI. Synthetic transaction data is used for experimentation and evaluation because real UPI transaction data is proprietary.

---

## 2. Problem Statement
Structuring is the deliberate practice of splitting a larger transaction into multiple sub-threshold micro-payments (typically $\le$ ₹2,000 in the UPI ecosystem) within a short window to evade transaction caps, velocity limits, or regulatory reporting triggers.

For example, an entity splitting a ₹5,500 payment into:
- ₹1,950
- ₹1,920
- ₹1,630
within a 2-minute window to the same merchant.

StructShield ingests transactions at scale, maintains in-memory rolling time windows, evaluates explainable multi-signal risk algorithms, and surfaces suspicious clusters for human compliance review.

---

## 3. Core Features
- **Decoupled Ingestion Path**: HTTP ingestion that hands events to an Apache Kafka messaging backbone (under 14 ms p95 in local load tests, section 12.1).
- **Sliding In-Memory Windows**: Redis 7 Sorted Sets maintain millisecond-precision 5-minute rolling transaction windows.
- **Explainable Multi-Signal Risk Scoring**: Transparent scoring engine evaluating cluster size, velocity spacing, near-ceiling proximity, round invoice targets, and device hardware consistency.
- **Deterministic Deduplication**: Fingerprint-based deduplication preventing redundant alert storms.
- **Compliance Analyst Portal**: Modern React dashboard for filtering clusters, inspecting transaction timelines, and recording audit decisions (`REVIEWED`, `DISMISSED`).
- **Synthetic Data Generator & Evaluator**: Scripting suite with ground truth labels to calculate precision, recall, F1 score, and latency benchmarks.

---

## 4. Architecture

```
                    SYNTHETIC / UPI TRANSACTION SOURCE
                                  |
                                  v
                         +----------------+
                         | Apache Kafka   |
                         | transactions   |
                         | topic          |
                         +-------+--------+
                                 |
                                 v
                       +-------------------+
                       | Spring Boot      |
                       | Detection Service|
                       +---------+---------+
                                 |
                     +-----------+-----------+
                     |                       |
                     v                       v
               +-----------+          +-------------+
               |   Redis   |          | PostgreSQL  |
               | Rolling   |          | Persistent  |
               | Windows   |          | Storage     |
               +-----------+          +------+------+
                                             |
                                             v
                                      Spring Boot API
                                             |
                                             v
                                      React Dashboard
                                             |
                                             v
                                      Compliance User
```

---

## 5. Technology Stack
- **Backend**: Java 21, Spring Boot 3.3.x (Web, JPA, Kafka, Security, Actuator, Flyway, Redis)
- **Messaging**: Apache Kafka (KRaft mode)
- **Window Cache**: Redis 7.2 (Sorted Sets)
- **Database**: PostgreSQL 16 (`NUMERIC(12,2)` for financial calculations)
- **Frontend**: React 18, Vite, TypeScript, Tailwind CSS, Lucide Icons
- **Security**: Spring Security 6, Stateless JWT, HttpOnly secure refresh cookies, BCrypt
- **Testing**: JUnit 5, Mockito, Testcontainers, Vitest, Playwright
- **Containerization**: Multi-stage Docker, Docker Compose

---

## 6. Folder Structure
```text
structshield/
├── backend/            # Spring Boot 3 Java 21 application
│   ├── src/main/java/com/structshield/
│   │   ├── config/     # Kafka, Redis, Security, Web configs
│   │   ├── ingestion/  # Ingestion controller & Kafka producer
│   │   ├── detection/  # Structuring detector & scoring engine
│   │   ├── domain/     # JPA entities & DTOs
│   │   ├── repository/ # Spring Data JPA repositories
│   │   ├── api/        # Compliance REST endpoints
│   │   ├── auth/       # JWT auth & user details service
│   │   ├── notification/# Alert dispatch & Kafka flag consumer
│   │   ├── simulator/  # Synthetic transaction generator
│   │   └── exception/  # RFC 7807 Global exception handler
│   └── src/main/resources/db/migration/ # Flyway SQL scripts
├── frontend/           # React + Vite + TypeScript dashboard
│   └── src/
│       ├── api/        # Axios client with auto-refresh interceptors
│       ├── components/ # Risk badges, timeline, review modals
│       └── pages/      # Dashboard, Flags, Merchant Details
├── docs/               # Technical specs & interview notes
├── scripts/            # Benchmarking and synthetic data scripts
└── docker-compose.yml  # Full local infrastructure orchestration
```

---

## 7. Database Schema & ERD
See [docs/database-design.md](file:///c:/Users/harip/Desktop/structshield/docs/database-design.md) for full data dictionary and ER diagram.

---

## 8. Detection Algorithm & Risk Scoring
Candidate clusters are filtered by:
- Individual amount $\le$ ₹2,000.00
- Minimum cluster size $\ge$ 3 transactions
- Rolling window $\le$ 5 minutes for the same Merchant & Payer pair

Risk score signals (Capped at 100):
1. **Cluster Size**: $+8$ per transaction (Max 30 pts)
2. **Time Spacing Velocity**: $< 30$s avg gap $\to +25$ pts; $< 120$s avg gap $\to +15$ pts
3. **Near ₹2,000 Ceiling**: Ratio of txs $\ge$ ₹1,800 $\times 20$ pts (Max 20 pts)
4. **Round Invoice Target**: Combined sum matches ₹500 intervals $\to +15$ pts
5. **Device Consistency**: Identical hardware hash across payments $\to +10$ pts

---

## 9. API Documentation
See [docs/api-design.md](file:///c:/Users/harip/Desktop/structshield/docs/api-design.md) for complete request/response schemas.
Interactive Swagger UI available at `http://localhost:8080/swagger-ui.html` when backend is running.

---

## 10. Local Setup & Running
```bash
# 1. Start Infrastructure
docker compose up -d postgres redis kafka

# 2. Run Backend
cd backend
./gradlew bootRun

# 3. Run Frontend
cd ../frontend
npm install
npm run dev
```

---

## 11. Testing Strategy
- Unit tests: `./gradlew test` (27 tests: detector, risk calculator, rolling window store, persistence, JWT, controllers)
- Integration tests: `./gradlew integrationTest` (5 tests in `src/integrationTest`). They boot the full application against real PostgreSQL 16, Redis 7.2 and Kafka 3.7 started with Testcontainers, so Docker must be running. `./gradlew integrationTest -Dit.mode=local` runs them against the `docker compose` services instead.
  - `StructuringPipelineIT` drives the real pipeline over HTTP: a ₹5,000 burst split into four payments is flagged end to end as one cluster with a risk score of exactly 90.00, spaced or above-threshold payments are not clustered, the flags API requires a JWT, and the pipeline metrics appear at `/actuator/prometheus`.
- Frontend unit tests: `npm test` (Vitest)
- End-to-end browser tests are not implemented yet (see [docs/testing-strategy.md](docs/testing-strategy.md)).
- Load test: see section 12.1 and [loadtest/README.md](loadtest/README.md).

---

## 12. Synthetic Data Generation & Evaluation
StructShield includes a deterministic 10,000-transaction evaluation harness (`scripts/evaluate-detector.py` and `scripts/evaluate-detector.mjs`) with labeled ground truth (normal retail vs. structured smurf attacks) to measure precision, recall, F1, and stream ingestion latency:

```bash
# Run benchmark with Python 3:
py scripts/evaluate-detector.py

# Or run with Node.js:
node scripts/evaluate-detector.mjs
```

### Empirical Benchmark Results (10,000 Transactions Dataset)

These numbers come from the offline harness, which evaluates the scoring rules in memory inside a single script. They do not include HTTP, Kafka, Redis or PostgreSQL. For end-to-end numbers from the running backend, see section 12.1.

| Metric | Measured Value | Operational Rationale |
| :--- | :--- | :--- |
| **Dataset Size** | 10,000 transactions | 9,000 normal retail transactions + 1,000 structured transactions |
| **Injected Clusters** | 247 synthetic clusters | Multi-transaction smurf rings ($N \ge 3$ txs within 5 min) |
| **Clusters Detected** | **237 / 247 (96.0%)** | Cluster-level detection recall across rolling sliding windows |
| **Precision** | **100.00%** | Zero false alerts triggered on genuine retail traffic |
| **False Positive Rate** | **0.00%** | Multi-signal weighting prevents alert storms on standard purchases |
| **Transaction Recall** | 23.70% | 1 alert represents a cluster of ~4 constituent micro-payments |
| **p50 Latency** | **0.20 µs** (< 0.001 ms) | In-memory stream window evaluation time |
| **p95 Latency** | **2.10 – 5.00 µs** | Tail latency under active sliding window calculation |
| **p99 Latency** | **4.60 – 8.00 µs** | Peak window clustering latency |
| **Throughput** | **> 625,000 tx/sec** | Single-threaded in-memory sliding window throughput |

### 12.1 Load Test Results (running backend)

Measured on 2026-11-29 with [`loadtest/k6/ingest-load.js`](loadtest/README.md). Each run sends transactions for 60 s at a constant rate, then waits for the Kafka backlog to drain. Pipeline latency runs from the event being published to Kafka until the detector finished with it, including any time spent waiting in the backlog.

**Machine:** Intel Core i5-12450H (8 cores, 12 threads), 15.7 GB RAM, Windows 11. Backend started with `./gradlew bootRun` on the host (JDK 21.0.2). PostgreSQL 16, Redis 7.2 and Kafka 3.7.0 from `docker compose` in Docker Desktop 29.8.0 (12 CPUs, 7.6 GiB allotted). k6 v2.4.0 on the same machine.

| Run | Rate (events/s) | Accepted / consumed | Flag events | Backlog drained after load | HTTP p95 (ms) | Pipeline p50 (ms) | Pipeline p95 (ms) | Pipeline p99 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Fresh backend | 200 | 11,950 / 11,950 | 2,367 | 228.5 s | 6.36 | 108,486 | > 120,000 | > 120,000 |
| Fresh backend | 40 | 2,401 / 2,401 | 477 | 5.5 s | 11.64 | 4,258 | 6,709 | 7,127 |
| Fresh backend | 20 | 1,201 / 1,201 | 240 | 1.5 s | 13.95 | 70 | 1,064 | 1,403 |
| Warm (2nd run, same backend) | 20 | 1,201 / 1,201 | 240 | 1.5 s | 7.68 | 29 | 225 | 355 |
| Warm (3rd run, same backend) | 40 | 2,400 / 2,400 | 479 | 1.5 s | 7.20 | 392 | 918 | 1,214 |

What this shows:

- **HTTP ingestion is not the bottleneck.** p95 stayed under 14 ms in every run (max 13.95 ms), with 0 failed requests.
- **The detector is the bottleneck.** `TransactionConsumer` runs on a single listener thread. Each event makes four sequential Redis calls, which averaged about 2.5 ms each between the host and Docker Desktop. Flagged events also do PostgreSQL work. Detection processing p95 was 84 to 111 ms per event. At 200 events/s the consumer averaged about 41 events/s (11,950 events in about 288 s), so the backlog grew for the whole run. Runs at 400 and 800 events/s were not attempted for that reason.
- **Warm, it keeps up at 20 events/s** with a pipeline p95 of 225 ms. At 40 events/s it still drains, but queueing pushes p95 to 918 ms, so that is close to its current capacity.
- Fresh-backend runs include JVM warm-up, which is why the fresh 20 events/s run has a much higher p95 than the warm one.
- **Detection was correct under load.** Across all runs, 1,907 structured bursts produced 1,907 clusters: 1,899 complete four-payment clusters scoring exactly 90.00, plus 8 bursts cut off at the end of a run. The ordinary payments produced no clusters. Flag events are about two per burst, because a cluster is published when it is created (third payment) and again when it is updated (fourth payment).
- Percentiles come from Prometheus histogram buckets, so they are accurate to the bucket width. "> 120,000" means above the histogram's largest finite bucket (120 s).

Raw k6 output and summary exports are in [`loadtest/results/`](loadtest/results/).

---

## 13. Security Implementation
- **Stateless JWT Authentication**: Short-lived access tokens (15m) paired with HttpOnly refresh cookies.
- **Explicit Development Secret Default**: `StructuringProperties.Jwt` and `application-dev.yml` default to an intentionally non-production placeholder string (`CHANGE_ME_IN_PRODUCTION_DEV_JWT_SECRET_KEY_MUST_BE_AT_LEAST_32_BYTES`).
- **Production Secret Requirement**: Outside development, `JWT_SECRET` **must** be set via an environment variable with a minimum 256-bit (32 bytes) cryptographically random key (e.g. `openssl rand -hex 32`).
- **Role-Based Access Control**: Strict `@PreAuthorize("hasAnyRole('COMPLIANCE_ANALYST', 'ADMIN')")` guarding flag investigation endpoints.
- **BCrypt Password Hashing**: Adaptive cost factor of 12 rounds for analyst credentials.
- **Rate Limiting (not implemented yet)**: `POST /api/transactions` is public and not rate-limited. Add a gateway or token-bucket limit before exposing it.

---

## 14. Cloud Readiness (AWS)
- Production targets: AWS ECS Fargate, AWS RDS PostgreSQL 16, Amazon ElastiCache Redis, and Amazon MSK.
- See [docs/deployment.md](docs/deployment.md).

---

## 15. Monitoring & Observability
- Spring Boot Actuator exposes health and Prometheus metrics at `/actuator/prometheus`, including Kafka consumer lag (`kafka_consumer_fetch_manager_records_lag*`).
- Pipeline metrics from `TransactionConsumer`:
  - `structshield_pipeline_latency_seconds` (histogram): Kafka publish until detection finished
  - `structshield_detection_processing_seconds` (histogram): time per event in the detector
  - `structshield_transactions_processed_total` and `structshield_flags_raised_total` (counters)
- Correlation IDs across Kafka events, logs and database records are not implemented yet.

---

## 16. Limitations
1. **Synthetic Data**: Simulated datasets cannot capture the full entropy of real-world retail payment traffic.
2. **Fixed Thresholds**: ₹2,000 ceiling is rule-configured; advanced evasion tactics using variable amounts require future machine learning models.
3. **Legitimate Bill Splitting**: Groups splitting restaurant bills or group shopping can register as false positives, requiring analyst review.

---

## 17. Future Roadmap
- **v2**: Machine learning risk scorer (Gradient Boosting) trained on reviewer feedback (`REVIEWED` vs `DISMISSED`).
- **v3**: Cross-merchant payer structuring detection (payer structuring across multiple distinct merchants).
- **v4**: Merchant appeal and automated KYC challenge workflow.

---

## 18. Resume Bullet Suggestions
- *Engineered an event-driven UPI payment structuring detection platform in Java 21 / Spring Boot 3 processing transactions via Kafka and Redis Sorted Sets.*
- *Architected an explainable multi-signal risk scoring engine that identifies artificial split payments within 5-minute rolling windows. In k6 load tests it detected 1,907 of 1,907 injected bursts with no false clusters on ordinary traffic, with HTTP ingestion under 14 ms p95 and a 225 ms p95 end-to-end pipeline latency at 20 events/s.*
- *Built Testcontainers integration tests (PostgreSQL 16, Redis 7.2, Kafka 3.7) and Micrometer/Prometheus pipeline metrics, run in GitHub Actions alongside 27 unit tests.*
- *Designed a CQRS-lite data model in PostgreSQL 16 with composite B-tree indexing and built a React compliance dashboard for reviewing high-risk clusters.*
