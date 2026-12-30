package com.platform.analyzer.infrastructure.integration;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

/**
 * Single-node OpenSearch for integration tests, using the same digest-pinned image as
 * {@code deployments/docker-compose.yaml}. Security plugin disabled, as in the compose file.
 * The digest must stay equal to the OpenSearch image reference in the compose file.
 */
public final class OpenSearchTestContainer {

    /** Manifest-list digest of opensearchproject/opensearch:2.18.0. */
    public static final String IMAGE =
            "opensearchproject/opensearch:2.18.0@sha256:7f6fa1efee8f39e94ca30a0a31f95d866c8a99f25a86e6cf6691142d1eab4f9e";

    private OpenSearchTestContainer() {
    }

    public static GenericContainer<?> create() {
        return new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withEnv("discovery.type", "single-node")
                .withEnv("DISABLE_SECURITY_PLUGIN", "true")
                .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
                .withExposedPorts(9200)
                .waitingFor(Wait.forHttp("/_cluster/health").forPort(9200).forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(3)));
    }

    public static String uri(GenericContainer<?> container) {
        return "http://" + container.getHost() + ":" + container.getMappedPort(9200);
    }
}
