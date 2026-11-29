package com.structshield.it;

import com.structshield.domain.Cluster;
import com.structshield.domain.ClusterStatus;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** End to end: HTTP ingest, Kafka, detector with the Redis window, PostgreSQL, then the HTTP API. */
class StructuringPipelineIT extends AbstractIntegrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Autowired TestRestTemplate http;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired MeterRegistry meters;

    private String merchant;
    private String payer;

    @BeforeEach
    void uniqueParties() {
        String id = UUID.randomUUID().toString().substring(0, 8);
        merchant = "merchant-" + id + "@okbank";
        payer = "payer-" + id + "@okbank";
    }

    @Test
    void structuredBurstIsFlaggedEndToEnd() {
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        // Rs. 5,000 split into four payments 10 s apart from one device:
        // size 30 (4 x 8, capped) + velocity 25 (avg gap 10 s) + near-ceiling 10 (2 of 4 >= 1,800)
        // + round total 15 (5,000) + same device 10 = 90.
        post("1900.00", "device-a", start);
        post("1900.00", "device-a", start.plusSeconds(10));
        post("600.00", "device-a", start.plusSeconds(20));
        post("600.00", "device-a", start.plusSeconds(30));

        Cluster cluster = await().atMost(TIMEOUT).until(() -> clusterWithCount(4), c -> c != null);
        assertThat(cluster.getRiskScore().toPlainString()).isEqualTo("90.00");
        assertThat(cluster.getTotalAmount()).isEqualByComparingTo("5000.00");
        assertThat(cluster.getStatus()).isEqualTo(ClusterStatus.OPEN);
        assertThat(cluster.getWindowStart()).isEqualTo(start);
        assertThat(cluster.getWindowEnd()).isEqualTo(start.plusSeconds(30));
        // The burst is tracked as one open cluster, updated as payments arrive, not one per payment.
        assertThat(clusters()).hasSize(1);
        assertThat(linkedTransactionCount(cluster.getId())).isEqualTo(4);

        ResponseEntity<Map> flags = http.exchange("/api/flags?size=100", HttpMethod.GET,
                new HttpEntity<>(authHeaders()), Map.class);
        assertThat(flags.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<?> content = (List<?>) flags.getBody().get("content");
        assertThat(content).anySatisfy(item -> {
            Map<?, ?> flag = (Map<?, ?>) item;
            assertThat(((Map<?, ?>) flag.get("merchant")).get("upiId")).isEqualTo(merchant);
            assertThat(((Map<?, ?>) flag.get("payer")).get("upiHandle")).isEqualTo(payer);
            assertThat(new BigDecimal(flag.get("riskScore").toString())).isEqualByComparingTo("90.00");
            assertThat(flag.get("transactionCount")).isEqualTo(4);
        });
    }

    @Test
    void spacedPaymentsAreNotFlagged() {
        double before = processed();
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        // Near-ceiling amounts, but six minutes apart: never three payments inside the five-minute window.
        for (int i = 0; i < 4; i++) {
            post("1900.00", "device-b", start.plusSeconds(i * 360L));
        }
        await().atMost(TIMEOUT).until(() -> processed() >= before + 4);
        assertThat(clusters()).isEmpty();
    }

    @Test
    void paymentsAboveThresholdAreNotClustered() {
        double before = processed();
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        for (int i = 0; i < 4; i++) {
            post("2500.00", "device-c", start.plusSeconds(i * 5L));
        }
        await().atMost(TIMEOUT).until(() -> processed() >= before + 4);
        assertThat(clusters()).isEmpty();
    }

    @Test
    void flagsApiRequiresAuthentication() {
        ResponseEntity<String> response = http.getForEntity("/api/flags", String.class);
        assertThat(response.getStatusCode().is4xxClientError()).isTrue();
    }

    @Test
    void pipelineMetricsAreRecordedAndExposed() {
        double processedBefore = processed();
        long latencyBefore = meters.timer("structshield.pipeline.latency").count();
        double flagsBefore = meters.counter("structshield.flags.raised").count();
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        // 5,000 total, 3 payments 5 s apart, one device: 24 + 25 + 13.33 + 15 + 10 = 87.33 (>= 70, flagged).
        post("1950.00", "device-d", start);
        post("1950.00", "device-d", start.plusSeconds(5));
        post("1100.00", "device-d", start.plusSeconds(10));

        await().atMost(TIMEOUT).until(() -> processed() >= processedBefore + 3);
        assertThat(meters.timer("structshield.pipeline.latency").count()).isGreaterThanOrEqualTo(latencyBefore + 3);
        assertThat(meters.timer("structshield.detection.processing").count()).isGreaterThanOrEqualTo(3);
        Cluster cluster = await().atMost(TIMEOUT).until(() -> clusterWithCount(3), c -> c != null);
        assertThat(cluster.getRiskScore().toPlainString()).isEqualTo("87.33");
        assertThat(meters.counter("structshield.flags.raised").count()).isGreaterThanOrEqualTo(flagsBefore + 1);

        ResponseEntity<String> scrape = http.getForEntity("/actuator/prometheus", String.class);
        assertThat(scrape.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(scrape.getBody())
                .contains("structshield_pipeline_latency_seconds_bucket")
                .contains("structshield_detection_processing_seconds_bucket")
                .contains("structshield_transactions_processed_total")
                .contains("structshield_flags_raised_total");
    }

    private void post(String amount, String device, Instant at) {
        Map<String, Object> request = Map.of(
                "merchantUpiId", merchant,
                "payerUpiHandle", payer,
                "amount", new BigDecimal(amount),
                "deviceHash", device,
                "occurredAt", at.toString());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = http.postForEntity("/api/transactions", new HttpEntity<>(request, headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    private HttpHeaders authHeaders() {
        // Default analyst account seeded by StructShieldApplication.seedDefaultUsers.
        ResponseEntity<Map> login = http.postForEntity("/api/auth/login",
                Map.of("username", "analyst", "password", "analyst123"), Map.class);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth((String) login.getBody().get("accessToken"));
        return headers;
    }

    private double processed() {
        return meters.counter("structshield.transactions.processed").count();
    }

    private List<Cluster> clusters() {
        return tx.execute(s -> entityManager.createQuery(
                        "select c from Cluster c where c.merchant.upiId = :m and c.payer.upiHandle = :p", Cluster.class)
                .setParameter("m", merchant)
                .setParameter("p", payer)
                .getResultList());
    }

    private Cluster clusterWithCount(int count) {
        return clusters().stream().filter(c -> c.getTransactionCount() == count).findFirst().orElse(null);
    }

    private long linkedTransactionCount(UUID clusterId) {
        return tx.execute(s -> ((Number) entityManager.createNativeQuery(
                        "select count(*) from cluster_transaction where cluster_id = :id")
                .setParameter("id", clusterId)
                .getSingleResult()).longValue());
    }
}
