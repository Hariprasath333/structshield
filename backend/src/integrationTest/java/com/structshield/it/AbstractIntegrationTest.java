package com.structshield.it;

import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Boots the full application against real PostgreSQL 16, Redis 7.2 and Kafka 3.7.
 *
 * <p>By default the infrastructure is started with Testcontainers (Docker required). With
 * {@code -Dit.mode=local} the tests reuse the docker compose services on localhost instead
 * ({@code docker compose up -d postgres redis kafka}); override their addresses with the usual
 * {@code SPRING_DATASOURCE_URL}, {@code SPRING_DATA_REDIS_PORT} and {@code SPRING_KAFKA_BOOTSTRAP_SERVERS}
 * variables if needed.
 */
// Spring Boot tests disable metrics export by default; the pipeline tests assert on the Prometheus scrape.
@AutoConfigureObservability(tracing = false)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractIntegrationTest {

    static final boolean LOCAL = "local".equalsIgnoreCase(System.getProperty("it.mode"));

    static final PostgreSQLContainer<?> POSTGRES;
    static final GenericContainer<?> REDIS;
    static final KafkaContainer KAFKA;

    static {
        if (LOCAL) {
            POSTGRES = null;
            REDIS = null;
            KAFKA = null;
        } else {
            POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("structshield")
                    .withUsername("structshield_user")
                    .withPassword("structshield_secure_pass");
            REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);
            KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.7.0"));
            // Started once and shared by every integration test class in this JVM;
            // Testcontainers removes them when the JVM exits.
            POSTGRES.start();
            REDIS.start();
            KAFKA.start();
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        if (LOCAL) {
            return; // application-dev.yml defaults (or environment variables) point at the compose services.
        }
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }
}
