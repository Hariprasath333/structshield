package com.structshield.ingestion;

import com.structshield.detection.ClusterCandidate;
import com.structshield.detection.ClusterPersistenceService;
import com.structshield.detection.StructuringDetector;
import com.structshield.domain.Cluster;
import com.structshield.notification.FlagEvent;
import com.structshield.notification.FlagProducer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Consumes transaction events, runs structuring detection and persists/publishes flagged clusters.
 *
 * <p>Metrics (exposed at {@code /actuator/prometheus}):
 * <ul>
 *   <li>{@code structshield.pipeline.latency}: Kafka record timestamp (set when the API published the
 *       event) until this listener finished, including the database commit for flagged clusters.
 *       Includes any time the event spent waiting in the Kafka backlog.</li>
 *   <li>{@code structshield.detection.processing}: time spent inside this listener for one event.</li>
 *   <li>{@code structshield.transactions.processed}: events processed successfully.</li>
 *   <li>{@code structshield.flags.raised}: flag events published (new or updated clusters).</li>
 * </ul>
 */
@Component
public class TransactionConsumer {

    private static final Logger log = LoggerFactory.getLogger(TransactionConsumer.class);

    private final StructuringDetector structuringDetector;
    private final ClusterPersistenceService persistenceService;
    private final FlagProducer flagProducer;
    private final Timer pipelineLatency;
    private final Timer processingTime;
    private final Counter transactionsProcessed;
    private final Counter flagsRaised;

    public TransactionConsumer(
            StructuringDetector structuringDetector,
            ClusterPersistenceService persistenceService,
            FlagProducer flagProducer,
            MeterRegistry meterRegistry
    ) {
        this.structuringDetector = structuringDetector;
        this.persistenceService = persistenceService;
        this.flagProducer = flagProducer;
        this.pipelineLatency = Timer.builder("structshield.pipeline.latency")
                .description("Time from the event being published to Kafka until detection finished")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(120))
                .register(meterRegistry);
        this.processingTime = Timer.builder("structshield.detection.processing")
                .description("Time spent processing one transaction event in the detector")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(10))
                .register(meterRegistry);
        this.transactionsProcessed = Counter.builder("structshield.transactions.processed")
                .description("Transaction events processed by the detector")
                .register(meterRegistry);
        this.flagsRaised = Counter.builder("structshield.flags.raised")
                .description("Flag events published for high-risk clusters")
                .register(meterRegistry);
    }

    @KafkaListener(
            topics = "#{@structuringProperties.topics.transactions}",
            groupId = "${spring.kafka.consumer.group-id:structshield-detection-group}",
            // One consumer thread per partition. Safe because events are keyed by merchant:payer:
            // a pair always maps to one partition, and a partition belongs to one thread (see KafkaConfig).
            concurrency = "#{@structuringProperties.topics.transactionsPartitions}"
    )
    public void consumeTransaction(TransactionEvent event,
                                   @Header(KafkaHeaders.RECEIVED_TIMESTAMP) long publishedAtMillis) {
        log.debug("TransactionConsumer processing transaction event [{}] for merchant [{}] and payer [{}]",
                event.transactionId(), event.merchantUpiId(), event.payerUpiHandle());

        Timer.Sample sample = Timer.start();
        try {
            process(event);
        } catch (Exception e) {
            log.error("Unhandled error processing transaction event [{}]: {}", event.transactionId(), e.getMessage(), e);
            throw e; // Allow Kafka error handler / retry logic to engage
        }
        sample.stop(processingTime);
        transactionsProcessed.increment();
        long latencyMillis = Math.max(0, System.currentTimeMillis() - publishedAtMillis);
        pipelineLatency.record(Duration.ofMillis(latencyMillis));
    }

    private void process(TransactionEvent event) {
        Optional<ClusterCandidate> candidateOpt = structuringDetector.processTransaction(event);
        if (candidateOpt.isEmpty() || !candidateOpt.get().isFlagWorthy()) {
            return;
        }
        ClusterCandidate candidate = candidateOpt.get();
        log.warn("Cluster candidate for merchant [{}] exceeded risk threshold with score [{}]",
                candidate.merchantUpiId(), candidate.riskScoreResult().totalScore());

        // 1. Transactionally persist cluster and associations in PostgreSQL
        Cluster persistedCluster = persistenceService.persistClusterCandidate(candidate);

        // 2. Publish flag event to Kafka
        List<String> reasons = candidate.riskScoreResult().signals().stream()
                .filter(s -> s.points() > 0)
                .map(s -> String.format("[%s: +%.1f pts] %s", s.name(), s.points(), s.explanation()))
                .toList();

        FlagEvent flagEvent = new FlagEvent(
                persistedCluster.getId(),
                persistedCluster.getMerchant().getId(),
                persistedCluster.getMerchant().getUpiId(),
                persistedCluster.getPayer().getUpiHandle(),
                persistedCluster.getTotalAmount(),
                persistedCluster.getTransactionCount(),
                persistedCluster.getRiskScore(),
                Instant.now(),
                reasons
        );

        flagProducer.publishFlag(flagEvent);
        flagsRaised.increment();
    }
}
