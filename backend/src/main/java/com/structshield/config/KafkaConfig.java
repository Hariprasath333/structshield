package com.structshield.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
@EnableKafka
public class KafkaConfig {

    private final StructuringProperties properties;

    public KafkaConfig(StructuringProperties properties) {
        this.properties = properties;
    }

    /**
     * The transactions topic. Its partition count is also the detection listener's concurrency
     * ({@code TransactionConsumer}), so each consumer thread owns whole partitions.
     *
     * <p>Why parallel consumption is safe: events are keyed by {@code merchant:payer}, so every event
     * for one pair lands on the same partition, and Kafka assigns a partition to exactly one consumer
     * in the group. One pair's events are therefore never processed by two threads at once, and they
     * are processed in publish order. Different pairs can run in parallel; the shared rows they touch
     * (merchant, payer) are written with atomic SQL in {@code ClusterPersistenceService}.
     *
     * <p>If the topic already exists with fewer partitions, Spring's KafkaAdmin adds partitions at
     * startup (it never removes them). Adding partitions changes which partition a key maps to, so
     * do it while the topic has no unconsumed backlog; otherwise one pair's older and newer events
     * could briefly be on different partitions.
     */
    @Bean
    public NewTopic transactionsTopic() {
        return TopicBuilder.name(properties.getTopics().getTransactions())
                .partitions(properties.getTopics().getTransactionsPartitions())
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic flagsTopic() {
        return TopicBuilder.name(properties.getTopics().getFlags())
                .partitions(3)
                .replicas(1)
                .build();
    }
}
