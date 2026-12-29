package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import ch.qos.logback.classic.Level;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.infrastructure.config.bean.OpenSearchRepositoryConfig;
import com.platform.analyzer.infrastructure.integration.LogCapture;
import com.platform.analyzer.infrastructure.integration.OpenSearchClientTestSupport;
import com.platform.analyzer.infrastructure.integration.OpenSearchTestContainer;
import org.apache.http.ssl.SSLContextBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Task 5.5 (closes V7; scenarios S15, S20, S21) against REAL OpenSearch servers, through the PRODUCTION adapters and
 * classifier. Reuses what earlier tests already prove and adds what was still open:
 * <ul>
 *   <li>already covered, not repeated: real 403 {@code cluster_block_exception} through the create adapter
 *       ({@code OpenSearchAnalysisRepositoryCreateIT.clusterBlockIsTransient}); real 401/403/409 and cluster block seen by
 *       the production classifier ({@code OpenSearchErrorStructureCharacterizationIT}); connection refused through the
 *       production adapter ({@code OpenSearchAnalysisRepositoryClientFailureTest});</li>
 *   <li>added here: a real 400 mapping error through the create adapter; a real write block through the lifecycle
 *       adapter; the real security plugin's 401 and 403 through the create adapter (permanent, ERROR marker, no credentials
 *       or response body in the log).</li>
 * </ul>
 * The security-enabled container uses test-only dummy credentials that protect nothing.
 */
@Tag("integration")
@Testcontainers
@DisplayName("Failure families against real OpenSearch servers (task 5.5)")
class OpenSearchFailureFamiliesIT {

    private static final String ADMIN_PASSWORD = "Tc7!kQ2#vLm9xZp";
    private static final String LIMITED_USER = "probe-user";
    private static final String LIMITED_PASSWORD = "Pr0be!User#4829qW";
    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final String ID = "chaos-crashloop-pod-1785406530123";

    @Container
    static final GenericContainer<?> PLAIN = OpenSearchTestContainer.create();

    @Container
    static final GenericContainer<?> SECURED = new GenericContainer<>(DockerImageName.parse(OpenSearchTestContainer.IMAGE))
            .withEnv("discovery.type", "single-node")
            .withEnv("OPENSEARCH_INITIAL_ADMIN_PASSWORD", ADMIN_PASSWORD)
            .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withExposedPorts(9200)
            .waitingFor(Wait.forHttps("/_cluster/health").forPort(9200).allowInsecure()
                    .withBasicCredentials("admin", ADMIN_PASSWORD)
                    .forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

    private static PersistableAnalysis analysis() {
        return PersistableAnalysis.fromEvent(new AiAnalysisEvent(
                "chaos-crashloop-pod", "chaos-validation", "CRITICAL_FAILURE", "root cause",
                List.of("kubectl get pods"), List.of("describe_pod"), true, "llama3.1", ANALYZED_AT, null));
    }

    private static String raw(String method, String uri, String user, String password, String body) throws Exception {
        SSLContext ssl = SSLContextBuilder.create().loadTrustMaterial(null, (c, a) -> true).build();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(uri)).header("Content-Type", "application/json");
        if (user != null) {
            builder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes()));
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = HttpClient.newBuilder().sslContext(ssl).build().send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return response.statusCode() + "|" + response.body();
    }

    private static String plainUri() {
        return OpenSearchTestContainer.uri(PLAIN);
    }

    private static String securedUri() {
        return "https://" + SECURED.getHost() + ":" + SECURED.getMappedPort(9200);
    }

    // ── real 400 mapping error through the create adapter ─────────────────────

    @Test
    @DisplayName("S15: a real 400 (document does not fit the index mapping) is a PERMANENT failure of the create adapter, not access denied, not transient")
    void mappingErrorIsPermanent() throws Exception {
        // an index whose mapping is incompatible with the service's document: verdict is numeric
        raw("DELETE", plainUri() + "/ai-analysis-reports", null, null, null);
        assertThat(raw("PUT", plainUri() + "/ai-analysis-reports", null, null,
                "{\"mappings\":{\"properties\":{\"verdict\":{\"type\":\"integer\"}}}}")).startsWith("200|");

        OpenSearchClientTestSupport.runner(plainUri(), null, null, false).run(context -> {
            assertThat(context).hasNotFailed();
            OpenSearchAnalysisRepository repository = new OpenSearchAnalysisRepository(
                    context.getBean(ElasticsearchOperations.class), mock(SpringDataAiAnalysisRepository.class));

            assertThatThrownBy(() -> repository.saveIfAbsent(analysis()))
                    .isInstanceOf(PermanentPersistenceException.class)
                    .isNotInstanceOf(PersistenceAccessDeniedException.class)
                    .satisfies(e -> {
                        OpenSearchFailureClassifier.Classification c = OpenSearchFailureClassifier.classify(e.getCause());
                        System.out.println("EVIDENCE 5.5 real 400 -> " + c);
                        assertThat(c.kind()).isEqualTo(OpenSearchFailureClassifier.Kind.PERMANENT);
                        assertThat(c.httpStatus()).isEqualTo(400);
                        assertThat(c.errorType()).isNotBlank();
                    });
        });
        raw("DELETE", plainUri() + "/ai-analysis-reports", null, null, null);
    }

    // ── real write block through the lifecycle adapter ────────────────────────

    @Test
    @DisplayName("S20: a real write block (403 cluster_block_exception) on the LIFECYCLE adapter is transient, applies nothing, and the same update succeeds once the block is lifted")
    void lifecycleWriteBlockIsTransient() throws Exception {
        raw("DELETE", plainUri() + "/ai-analysis-reports", null, null, null);
        OpenSearchClientTestSupport.runner(plainUri(), null, null, false)
                .withPropertyValues("platform.storage.type=opensearch")
                .withUserConfiguration(OpenSearchRepositoryConfig.class, OpenSearchAnalysisRepository.class,
                        OpenSearchLifecycleRepositoryAdapter.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    IndexOperations indexOps = context.getBean(ElasticsearchOperations.class).indexOps(AiAnalysisDocument.class);
                    if (!indexOps.exists()) {
                        indexOps.createWithMapping();
                    }
                    assertThat(context.getBean(OpenSearchAnalysisRepository.class).saveIfAbsent(analysis())).isEqualTo(PersistenceOutcome.CREATED);
                    OpenSearchLifecycleRepositoryAdapter lifecycle = context.getBean(OpenSearchLifecycleRepositoryAdapter.class);
                    SpringDataAiAnalysisRepository repository = context.getBean(SpringDataAiAnalysisRepository.class);
                    Instant resolvedAt = Instant.parse("2026-07-30T10:20:00.250Z");

                    assertThat(raw("PUT", plainUri() + "/ai-analysis-reports/_settings", null, null, "{\"index.blocks.write\":true}")).startsWith("200|");
                    try {
                        assertThatThrownBy(() -> lifecycle.updateStatus(ID, AnalysisStatus.DISMISSED, resolvedAt, "r"))
                                .isInstanceOf(TransientPersistenceException.class)
                                .satisfies(e -> {
                                    OpenSearchFailureClassifier.Classification c = OpenSearchFailureClassifier.classify(e.getCause());
                                    assertThat(c.kind()).isEqualTo(OpenSearchFailureClassifier.Kind.TRANSIENT);
                                    assertThat(c.httpStatus()).isEqualTo(403);
                                    assertThat(c.errorType()).isEqualTo("cluster_block_exception");
                                });
                    } finally {
                        raw("PUT", plainUri() + "/ai-analysis-reports/_settings", null, null, "{\"index.blocks.write\":false}");
                    }
                    assertThat(repository.findById(ID).orElseThrow().getStatus()).as("nothing was applied").isEqualTo("PENDING");

                    assertThat(lifecycle.updateStatus(ID, AnalysisStatus.DISMISSED, resolvedAt, "r").outcome())
                            .isEqualTo(LifecycleUpdateOutcome.APPLIED);
                });
        raw("DELETE", plainUri() + "/ai-analysis-reports", null, null, null);
    }

    // ── the real security plugin through the create adapter ────────────────────

    @Test
    @DisplayName("S21: the real security plugin's 401 (bad credentials) and 403 (user without permissions) are PERMANENT PersistenceAccessDeniedException; one ERROR marker each; no credentials and no response body in the log; a valid administrator succeeds")
    void securityPluginFailuresAreAccessDenied() throws Exception {
        assertThat(raw("PUT", securedUri() + "/_plugins/_security/api/internalusers/" + LIMITED_USER, "admin", ADMIN_PASSWORD,
                "{\"password\":\"" + LIMITED_PASSWORD + "\"}")).startsWith("201|");
        String wrongPassword = "wrong-Password-1!";

        // control: the same write with valid administrator credentials succeeds, so the failures below are about access
        OpenSearchClientTestSupport.runner(securedUri(), "admin", ADMIN_PASSWORD, true).run(context -> {
            assertThat(context).hasNotFailed();
            OpenSearchAnalysisRepository repository = new OpenSearchAnalysisRepository(
                    context.getBean(ElasticsearchOperations.class), mock(SpringDataAiAnalysisRepository.class));
            assertThat(repository.saveIfAbsent(analysis())).isEqualTo(PersistenceOutcome.CREATED);
        });

        String[][] attempts = {{"admin", wrongPassword, "401"}, {LIMITED_USER, LIMITED_PASSWORD, "403"}};
        for (String[] attempt : attempts) {
            try (LogCapture logs = new LogCapture("com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchFailureTranslator")) {
                OpenSearchClientTestSupport.runner(securedUri(), attempt[0], attempt[1], true).run(context -> {
                    assertThat(context).hasNotFailed();
                    OpenSearchAnalysisRepository repository = new OpenSearchAnalysisRepository(
                            context.getBean(ElasticsearchOperations.class), mock(SpringDataAiAnalysisRepository.class));

                    assertThatThrownBy(() -> repository.saveIfAbsent(analysis()))
                            .as("HTTP " + attempt[2])
                            .isInstanceOf(PersistenceAccessDeniedException.class)
                            .isInstanceOf(PermanentPersistenceException.class)
                            .satisfies(e -> {
                                assertThat(e.getMessage()).contains("HTTP " + attempt[2]);
                                assertThat(e.getMessage()).doesNotContain(attempt[1]);
                                OpenSearchFailureClassifier.Classification c = OpenSearchFailureClassifier.classify(e.getCause());
                                assertThat(c.kind()).isEqualTo(OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
                                assertThat(c.httpStatus()).isEqualTo(Integer.parseInt(attempt[2]));
                            });
                });
                List<String> errors = logs.messages(Level.ERROR);
                assertThat(errors).as("one ERROR per failure").hasSize(1);
                assertThat(errors.get(0)).contains("[PERSISTENCE-ACCESS-DENIED]", "httpStatus=" + attempt[2]);
                assertThat(logs.events()).allSatisfy(e -> {
                    assertThat(e.getFormattedMessage()).doesNotContain(attempt[1]).doesNotContain(ADMIN_PASSWORD);
                    assertThat(e.getFormattedMessage()).doesNotContain("no permissions for").doesNotContain("Unauthorized");
                });
            }
        }
    }
}
