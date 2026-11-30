package com.structshield.it;

import com.structshield.config.StructuringProperties;
import com.structshield.domain.Cluster;
import com.structshield.domain.TransactionStatus;
import com.structshield.ingestion.TransactionEvent;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Parallel detection across merchant:payer pairs, and idempotence under Kafka redelivery. */
class DetectionConcurrencyIT extends AbstractIntegrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String[] BURST = {"1900.00", "1900.00", "600.00", "600.00"};

    @Autowired TestRestTemplate http;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired MeterRegistry meters;
    @Autowired KafkaTemplate<String, Object> kafka;
    @Autowired StructuringProperties properties;

    @Test
    void parallelBurstsFromManyPairsAreEachDetectedOnce() throws Exception {
        String run = UUID.randomUUID().toString().substring(0, 8);
        int merchants = 5;
        int payersPerMerchant = 8;
        List<String[]> pairs = new ArrayList<>();
        for (int m = 0; m < merchants; m++) {
            for (int p = 0; p < payersPerMerchant; p++) {
                pairs.add(new String[]{"shop" + m + "-" + run + "@okbank", "payer" + m + "x" + p + "-" + run + "@okbank"});
            }
        }
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        double before = processed();

        // Each pair sends its own burst in order (as one payer would); all pairs run at the same time.
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<?>> sends = new ArrayList<>();
            for (String[] pair : pairs) {
                sends.add(pool.submit(() -> {
                    for (int i = 0; i < BURST.length; i++) {
                        post(pair[0], pair[1], BURST[i], "device-" + pair[1], start.plusSeconds(i * 10L));
                    }
                }));
            }
            for (Future<?> send : sends) {
                send.get();
            }
        } finally {
            pool.shutdown();
        }

        await().atMost(TIMEOUT).until(() -> processed() >= before + pairs.size() * BURST.length);
        await().atMost(TIMEOUT).until(() -> pairs.stream().allMatch(p -> {
            List<Cluster> c = clusters(p[0], p[1]);
            return c.size() == 1 && c.get(0).getTransactionCount() == 4;
        }));

        for (String[] pair : pairs) {
            List<Cluster> found = clusters(pair[0], pair[1]);
            assertThat(found).as("clusters for %s", pair[1]).hasSize(1);
            Cluster cluster = found.get(0);
            assertThat(cluster.getRiskScore().toPlainString()).as("score for %s", pair[1]).isEqualTo("90.00");
            assertThat(cluster.getTotalAmount()).isEqualByComparingTo("5000.00");
            assertThat(linkedTransactions(cluster.getId())).as("linked for %s", pair[1]).isEqualTo(4);
        }
        for (int m = 0; m < merchants; m++) {
            String merchant = "shop" + m + "-" + run + "@okbank";
            // Shared by 8 pairs processed on different threads: the highest score must win.
            assertThat(merchantRisk(merchant)).as("aggregate risk for %s", merchant).isEqualByComparingTo("90.00");
            assertThat(count("select count(*) from merchant where upi_id = :v", merchant)).isEqualTo(1);
        }
    }

    @Test
    void redeliveredEventsDoNotCreateASecondClusterOrExtraLinks() {
        String id = UUID.randomUUID().toString().substring(0, 8);
        String merchant = "redeliver-" + id + "@okbank";
        String payer = "payer-" + id + "@okbank";
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        List<TransactionEvent> events = new ArrayList<>();
        for (int i = 0; i < BURST.length; i++) {
            events.add(new TransactionEvent(UUID.randomUUID(), merchant, "Redelivery Store", payer,
                    new BigDecimal(BURST[i]), null, "device-r", TransactionStatus.SUCCESS,
                    start.plusSeconds(i * 10L), null));
        }

        double before = processed();
        sendToKafka(events);
        await().atMost(TIMEOUT).until(() -> processed() >= before + 4);
        Cluster first = await().atMost(TIMEOUT).until(() -> {
            List<Cluster> c = clusters(merchant, payer);
            return c.size() == 1 && c.get(0).getTransactionCount() == 4 ? c.get(0) : null;
        }, c -> c != null);

        // Kafka redelivery: the very same events, same key, sent again.
        sendToKafka(events);
        await().atMost(TIMEOUT).until(() -> processed() >= before + 8);

        List<Cluster> after = clusters(merchant, payer);
        assertThat(after).hasSize(1);
        assertThat(after.get(0).getId()).isEqualTo(first.getId());
        assertThat(after.get(0).getTransactionCount()).isEqualTo(4);
        assertThat(after.get(0).getRiskScore().toPlainString()).isEqualTo("90.00");
        assertThat(linkedTransactions(first.getId())).isEqualTo(4);
        assertThat(count("select count(*) from transaction t join payer p on p.id = t.payer_id where p.upi_handle = :v", payer))
                .isEqualTo(4);
    }

    private void sendToKafka(List<TransactionEvent> events) {
        String topic = properties.getTopics().getTransactions();
        for (TransactionEvent e : events) {
            kafka.send(topic, e.merchantUpiId() + ":" + e.payerUpiHandle(), e).join();
        }
    }

    private void post(String merchant, String payer, String amount, String device, Instant at) {
        Map<String, Object> request = Map.of("merchantUpiId", merchant, "payerUpiHandle", payer,
                "amount", new BigDecimal(amount), "deviceHash", device, "occurredAt", at.toString());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = http.postForEntity("/api/transactions", new HttpEntity<>(request, headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    private double processed() {
        return meters.counter("structshield.transactions.processed").count();
    }

    private List<Cluster> clusters(String merchant, String payer) {
        return tx.execute(s -> entityManager.createQuery(
                        "select c from Cluster c where c.merchant.upiId = :m and c.payer.upiHandle = :p", Cluster.class)
                .setParameter("m", merchant).setParameter("p", payer).getResultList());
    }

    private BigDecimal merchantRisk(String merchant) {
        return tx.execute(s -> (BigDecimal) entityManager.createNativeQuery(
                        "select aggregate_risk_score from merchant where upi_id = :m")
                .setParameter("m", merchant).getSingleResult());
    }

    private long linkedTransactions(UUID clusterId) {
        return tx.execute(s -> ((Number) entityManager.createNativeQuery(
                        "select count(*) from cluster_transaction where cluster_id = :id")
                .setParameter("id", clusterId).getSingleResult()).longValue());
    }

    private long count(String sql, String value) {
        return tx.execute(s -> ((Number) entityManager.createNativeQuery(sql)
                .setParameter("v", value).getSingleResult()).longValue());
    }
}
