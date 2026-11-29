# StructShield — Testing & Quality Strategy

## 1. Test Pyramid Overview

```
         /\
        /  \        End-to-End Tests (Playwright: Web UI to Backend)
       /----\
      /      \      Integration Tests (Testcontainers: PostgreSQL + Kafka + Redis)
     /--------\
    /          \    Unit Tests (JUnit 5, Mockito: Detector, Risk Calculator, Store)
   /------------\
```

---

## 2. Test Layers

### 2.1 Backend Unit Tests
- **`StructuringDetectorTest`**:
  - Validates filtering: ignores amounts $> ₹2,000.
  - Cluster size boundary: 1 or 2 transactions do NOT form a cluster candidate.
  - Threshold triggers: exactly 3 and $>3$ transactions trigger candidate generation.
  - Time window boundary: transactions outside 5 minutes are pruned.
- **`RiskScoreCalculatorTest`**:
  - Boundary conditions: maximum score cap at 100.
  - Score accumulation: individual signal checks (tight vs loose timing, near-ceiling ratios, round target totals, device consistency).
  - Mixed scenarios: legitimate spread payments scoring below 70 threshold.
- **`RollingWindowStoreTest`**:
  - Redis sorted set window addition, retrieval, range queries, and TTL verification.

### 2.2 Integration Tests (Testcontainers)
- Source set `backend/src/integrationTest`, run with `./gradlew integrationTest` (also in CI after the unit tests).
- Spawns real ephemeral Docker containers, shared by all integration test classes in the JVM:
  - `postgres:16-alpine`
  - `redis:7.2-alpine`
  - `apache/kafka:3.7.0`
- `-Dit.mode=local` skips Testcontainers and uses the `docker compose` services on localhost.
- `StructuringPipelineIT` validates the event lifecycle through the real HTTP API:
  `POST /api/transactions` $\to$ Kafka topic `transactions` $\to$ `TransactionConsumer` $\to$ `RollingWindowStore` $\to$ `StructuringDetector` $\to$ PostgreSQL `cluster` table $\to$ `GET /api/flags`.
  - A ₹5,000 burst (₹1,900 + ₹1,900 + ₹600 + ₹600, 10 s apart, one device) becomes one OPEN cluster with four linked transactions and a risk score of exactly 90.00.
  - Payments six minutes apart, and payments above ₹2,000, produce no cluster.
  - `GET /api/flags` without a JWT is rejected.
  - The pipeline metrics are recorded and exposed at `/actuator/prometheus`.
- Publishing to the Kafka `flags` topic is not asserted yet.

### 2.3 Frontend Tests (Vitest + React Testing Library)
- `RiskBadge`: rendering with appropriate styling per score tier.
- `RiskSignalList`: signal points and explanation visualization.
- `ClusterTimeline`: transaction timeline rendering.
- `ReviewModal`: state updates on confirm.

### 2.4 End-to-End Verification (Playwright, planned)
Not implemented yet: there is no Playwright dependency or test in `frontend/`. The intended scenario:
  1. Ingests 3 rapid sub-₹2,000 transactions.
  2. Waits for detection and cluster persistence.
  3. Authenticates analyst in React UI.
  4. Verifies cluster appearance in flags table.
  5. Opens cluster detail and reviews signals.
  6. Submits review action and verifies state change to `REVIEWED`.
