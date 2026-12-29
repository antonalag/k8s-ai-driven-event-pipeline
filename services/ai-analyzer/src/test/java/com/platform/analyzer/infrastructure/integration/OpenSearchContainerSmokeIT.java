package com.platform.analyzer.infrastructure.integration;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.AiAnalysisDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestHighLevelClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.data.OpenSearchDataAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.springframework.data.elasticsearch.core.RefreshPolicy;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 1.4 smoke test: the digest-pinned OpenSearch container starts, the service's own
 * {@link AiAnalysisDocument} mapping is created, and one document is indexed and read back through
 * the same Spring Data OpenSearch template the service uses. The service classpath has
 * {@code opensearch-rest-high-level-client} and no {@code opensearch-java}, so the template is the
 * RestHighLevelClient-based one (see evidence.md, finding F-2). Run with {@code ./gradlew :services:ai-analyzer:integrationTest}.
 */
@Tag("integration")
@Testcontainers
@DisplayName("OpenSearch container smoke test (task 1.4)")
class OpenSearchContainerSmokeIT {

    @Container
    static final GenericContainer<?> OPENSEARCH = OpenSearchTestContainer.create();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JacksonAutoConfiguration.class,
                    OpenSearchRestClientAutoConfiguration.class,
                    OpenSearchRestHighLevelClientAutoConfiguration.class,
                    OpenSearchDataAutoConfiguration.class))
            .withPropertyValues("opensearch.uris=" + OpenSearchTestContainer.uri(OPENSEARCH));

    @Test
    @DisplayName("creates the AiAnalysisDocument mapping and indexes one document")
    void indexesOneDocumentWithServiceMapping() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            ElasticsearchOperations operations = context.getBean(ElasticsearchOperations.class);

            IndexOperations indexOps = operations.indexOps(AiAnalysisDocument.class);
            if (indexOps.exists()) {
                indexOps.delete();
            }
            assertThat(indexOps.createWithMapping()).isTrue();

            AiAnalysisDocument document = AiAnalysisDocument.from(PersistableAnalysis.local(new AiAnalysis(
                    "smoke-pod", "smoke-ns", "CRITICAL_FAILURE", "smoke root cause",
                    List.of("kubectl get pods"), List.of("describe_pod"), true, "smoke-model"),
                    Instant.parse("2026-07-30T10:15:30.123Z")));
            operations.withRefreshPolicy(RefreshPolicy.IMMEDIATE).save(document);

            AiAnalysisDocument read = operations.get(document.getId(), AiAnalysisDocument.class);
            assertThat(read).isNotNull();
            assertThat(read.getPodName()).isEqualTo("smoke-pod");
            assertThat(read.getStatus()).isEqualTo("PENDING");
            assertThat(read.getAnalyzedAt()).isNotNull();
            assertThat(indexOps.getMapping()).containsKeys("properties");
        });
    }
}
