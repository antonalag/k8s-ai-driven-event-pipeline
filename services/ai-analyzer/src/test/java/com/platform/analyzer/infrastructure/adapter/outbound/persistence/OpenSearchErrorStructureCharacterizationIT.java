package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.infrastructure.integration.OpenSearchClientTestSupport;
import com.platform.analyzer.infrastructure.integration.OpenSearchTestContainer;
import com.platform.analyzer.infrastructure.integration.OpenSearchClientTestSupport.Probe;
import org.apache.http.ssl.SSLContextBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.opensearch.OpenSearchStatusException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.elasticsearch.UncategorizedElasticsearchException;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.springframework.data.elasticsearch.core.RefreshPolicy;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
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
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 1.5: characterization, through the service's real client stack and a real OpenSearch container, of the
 * exception structure produced by version conflicts, cluster blocks and security-plugin answers (401, 403).
 * Two containers with the same digest-pinned image: one with the security plugin disabled (as the service's
 * compose file) and one with it enabled (self-signed HTTPS; test-only dummy credentials).
 * The assertions are made on the production {@link OpenSearchFailureClassifier}.
 */
@Tag("integration")
@Testcontainers
@DisplayName("Real OpenSearch error structure through the real client (task 1.5)")
class OpenSearchErrorStructureCharacterizationIT {

    /** Test-only dummy credentials for a throwaway container; they protect nothing. */
    private static final String ADMIN_PASSWORD = "Tc7!kQ2#vLm9xZp";
    private static final String LIMITED_USER = "probe-user";
    private static final String LIMITED_PASSWORD = "Pr0be!User#4829qW";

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

    // ── helpers ───────────────────────────────────────────────────────────────

    private static void withTemplate(String uri, String user, String password, boolean trustAll,
                                     java.util.function.Consumer<ElasticsearchOperations> action) {
        OpenSearchClientTestSupport.runner(uri, user, password, trustAll).run(context -> {
            assertThat(context).hasNotFailed();
            action.accept(context.getBean(ElasticsearchOperations.class));
        });
    }

    private static Throwable catching(Runnable runnable) {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        try {
            runnable.run();
        } catch (Throwable t) {
            thrown.set(t);
        }
        assertThat(thrown.get()).as("the real client must throw").isNotNull();
        return thrown.get();
    }

    private static String plainUri() {
        return OpenSearchTestContainer.uri(PLAIN);
    }

    private static String securedUri() {
        return "https://" + SECURED.getHost() + ":" + SECURED.getMappedPort(9200);
    }

    private static String raw(String method, String uri, String user, String password, String body) throws Exception {
        SSLContext ssl = SSLContextBuilder.create().loadTrustMaterial(null, (c, a) -> true).build();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(uri)).header("Content-Type", "application/json");
        if (user != null) {
            builder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes()));
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = HttpClient.newBuilder().sslContext(ssl).build()
                .send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return response.statusCode() + "|" + response.body();
    }

    private static void report(String label, Throwable failure, OpenSearchFailureClassifier.Classification extraction) {
        Throwable cause = failure.getCause();
        System.out.println("EVIDENCE real " + label + " -> " + failure.getClass().getName()
                + " | cause=" + (cause == null ? null : cause.getClass().getName())
                + " | suppressedOnCause=" + (cause == null ? 0 : cause.getSuppressed().length)
                + " | classification=" + extraction);
    }

    // ── plain container (security disabled, as in the service's compose file) ──

    @Test
    @DisplayName("CREATE conflict (409) and stale seq_no/primary_term conflict, 403 cluster_block_exception")
    void conflictsAndClusterBlock() throws Exception {
        withTemplate(plainUri(), null, null, false, operations -> {
            IndexOperations indexOps = operations.indexOps(Probe.class);
            if (indexOps.exists()) {
                indexOps.delete();
            }
            indexOps.createWithMapping();
            ElasticsearchOperations immediate = operations.withRefreshPolicy(RefreshPolicy.IMMEDIATE);
            IndexCoordinates index = IndexCoordinates.of("characterization-idx");

            // 409 on CREATE
            immediate.index(OpenSearchClientTestSupport.createQuery("d1"), index);
            Throwable create409 = catching(() -> immediate.index(OpenSearchClientTestSupport.createQuery("d1"), index));
            OpenSearchFailureClassifier.Classification e409 = OpenSearchFailureClassifier.classify(create409);
            report("create-409", create409, e409);
            assertThat(create409).isInstanceOf(UncategorizedElasticsearchException.class);
            assertThat(create409).isNotInstanceOf(OptimisticLockingFailureException.class);
            assertThat(create409.getCause()).isInstanceOf(OpenSearchStatusException.class);
            assertThat(e409).isEqualTo(new OpenSearchFailureClassifier.Classification(OpenSearchFailureClassifier.Kind.TRANSIENT, 409, "version_conflict_engine_exception"));

            // stale version on save: the dismissed state survives
            Probe fresh = operations.get("d1", Probe.class);
            Probe stale = operations.get("d1", Probe.class);
            assertThat(fresh.seqNoPrimaryTerm).isNotNull();
            fresh.status = "DISMISSED";
            immediate.save(fresh);
            stale.status = "REMEDIATED";
            Throwable lock = catching(() -> immediate.save(stale));
            OpenSearchFailureClassifier.Classification eLock = OpenSearchFailureClassifier.classify(lock);
            report("stale-seq-no", lock, eLock);
            assertThat(lock).isInstanceOf(OptimisticLockingFailureException.class);
            assertThat(eLock).isEqualTo(new OpenSearchFailureClassifier.Classification(OpenSearchFailureClassifier.Kind.TRANSIENT, 409, "version_conflict_engine_exception"));
            assertThat(operations.get("d1", Probe.class).status).isEqualTo("DISMISSED");

            // 403 cluster_block_exception
            try {
                raw("PUT", plainUri() + "/characterization-idx/_settings", null, null, "{\"index.blocks.write\":true}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            Throwable block = catching(() -> immediate.index(OpenSearchClientTestSupport.createQuery("d2"), index));
            OpenSearchFailureClassifier.Classification eBlock = OpenSearchFailureClassifier.classify(block);
            report("cluster-block-403", block, eBlock);
            assertThat(block.getCause()).isInstanceOf(OpenSearchStatusException.class);
            assertThat(((OpenSearchStatusException) block.getCause()).getMetadataKeys()).isEmpty();
            assertThat(eBlock).isEqualTo(new OpenSearchFailureClassifier.Classification(OpenSearchFailureClassifier.Kind.TRANSIENT, 403, "cluster_block_exception"));
            try {
                raw("PUT", plainUri() + "/characterization-idx/_settings", null, null, "{\"index.blocks.write\":false}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    // ── secured container (security plugin enabled) ───────────────────────────

    @Test
    @DisplayName("401 (bad credentials) and 403 (user without permissions) as answered by the security plugin")
    void securityPluginAnswers() throws Exception {
        // What the server really sends.
        String unauthorized = raw("GET", securedUri() + "/", "admin", "wrong-Password-1!", null);
        System.out.println("EVIDENCE raw 401 (bad password) -> " + unauthorized);
        assertThat(unauthorized).isEqualTo("401|Unauthorized");   // plain text: no JSON, no error.type
        assertThat(raw("GET", securedUri() + "/", null, null, null)).isEqualTo("401|Unauthorized");

        String created = raw("PUT", securedUri() + "/_plugins/_security/api/internalusers/" + LIMITED_USER,
                "admin", ADMIN_PASSWORD, "{\"password\":\"" + LIMITED_PASSWORD + "\"}");
        assertThat(created).startsWith("201|");
        String forbidden = raw("PUT", securedUri() + "/characterization-idx/_create/x",
                LIMITED_USER, LIMITED_PASSWORD, "{\"status\":\"PENDING\"}");
        System.out.println("EVIDENCE raw 403 (user without roles) -> " + forbidden);
        assertThat(forbidden).startsWith("403|").contains("\"type\":\"security_exception\"");

        // What the service's client stack surfaces for the same answers.
        withTemplate(securedUri(), "admin", "wrong-Password-1!", true, operations -> {
            Throwable failure = catching(() -> operations.index(OpenSearchClientTestSupport.createQuery("a1"),
                    IndexCoordinates.of("characterization-idx")));
            OpenSearchFailureClassifier.Classification extraction = OpenSearchFailureClassifier.classify(failure);
            report("security-401-bad-password", failure, extraction);
            assertThat(failure).isInstanceOf(UncategorizedElasticsearchException.class);
            assertThat(failure.getCause()).isInstanceOf(OpenSearchStatusException.class);
            assertThat(extraction).isEqualTo(new OpenSearchFailureClassifier.Classification(OpenSearchFailureClassifier.Kind.ACCESS_DENIED, 401, null));
        });
        withTemplate(securedUri(), LIMITED_USER, LIMITED_PASSWORD, true, operations -> {
            Throwable failure = catching(() -> operations.index(OpenSearchClientTestSupport.createQuery("a2"),
                    IndexCoordinates.of("characterization-idx")));
            OpenSearchFailureClassifier.Classification extraction = OpenSearchFailureClassifier.classify(failure);
            report("security-403-no-permission", failure, extraction);
            assertThat(failure).isInstanceOf(UncategorizedElasticsearchException.class);
            assertThat(extraction).isEqualTo(new OpenSearchFailureClassifier.Classification(OpenSearchFailureClassifier.Kind.ACCESS_DENIED, 403, "security_exception"));
        });
    }
}
