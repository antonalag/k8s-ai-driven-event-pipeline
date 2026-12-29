package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.infrastructure.integration.OpenSearchClientTestSupport;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 1.5: the REAL client stack of the service ({@code OpenSearchRestTemplate} built by the starter's
 * auto-configuration) against a minimal HTTP server that returns canned status/body pairs. Only the server
 * side is simulated; the exception structure is whatever the real client produces. It covers answers that a
 * real OpenSearch cannot be made to give on demand (empty or non-JSON bodies, proxy errors, refused
 * connections) and needs no Docker. The classification is the production {@link OpenSearchFailureClassifier}.
 */
@DisplayName("Real client against canned HTTP answers (task 1.5)")
class OpenSearchClientErrorStubServerTest {

    private record Answer(int status, String contentType, String body) {
    }

    private static Throwable fail(Answer answer) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            if (answer.contentType() != null) {
                exchange.getResponseHeaders().add("Content-Type", answer.contentType());
            }
            exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            return run("http://127.0.0.1:" + server.getAddress().getPort());
        } finally {
            server.stop(0);
        }
    }

    private static Throwable run(String uri) {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        OpenSearchClientTestSupport.runner(uri, null, null, false).run(context -> {
            ElasticsearchOperations operations = context.getBean(ElasticsearchOperations.class);
            try {
                operations.index(OpenSearchClientTestSupport.createQuery("d1"), IndexCoordinates.of("characterization-idx"));
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        assertThat(thrown.get()).as("the real client must throw for this answer").isNotNull();
        return thrown.get();
    }

    private static OpenSearchFailureClassifier.Classification check(Answer answer, Integer status, String type, OpenSearchFailureClassifier.Kind kind) throws Exception {
        Throwable failure = fail(answer);
        OpenSearchFailureClassifier.Classification classification = OpenSearchFailureClassifier.classify(failure);
        System.out.println("EVIDENCE stub " + answer.status() + " ct=" + answer.contentType() + " body='"
                + answer.body().replace("\n", " ") + "' -> " + failure.getClass().getSimpleName()
                + " cause=" + (failure.getCause() == null ? null : failure.getCause().getClass().getSimpleName())
                + " classification=" + classification);
        assertThat(classification).isEqualTo(new OpenSearchFailureClassifier.Classification(kind, status, type));
        return classification;
    }

    @Test
    @DisplayName("403 with empty body: no type, HTTP fallback, permanent")
    void forbiddenEmptyBody() throws Exception {
        check(new Answer(403, null, ""), 403, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
    }

    @Test
    @DisplayName("403 with an HTML or plain-text body: no type, permanent")
    void forbiddenNonJsonBody() throws Exception {
        check(new Answer(403, "text/html", "<html><body>Forbidden</body></html>"), 403, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
        check(new Answer(403, "text/plain", "Forbidden"), 403, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
    }

    @Test
    @DisplayName("401 with empty body or with a JSON body that has a status but no error.type: permanent by HTTP status")
    void unauthorizedWithoutType() throws Exception {
        check(new Answer(401, null, ""), 401, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
        check(new Answer(401, "application/json", "{\"status\":401}"), 401, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
        check(new Answer(401, "application/json", "{\"error\":{\"reason\":\"x\"},\"status\":401}"), 401, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
    }

    /**
     * F-4 / H-15: when the JSON error body has no numeric "status" field, the client builds an
     * OpenSearchStatusException whose status() is null and spring-data-opensearch's own OpenSearchExceptionTranslator
     * throws a NullPointerException. The original exception is neither the cause nor suppressed, so neither the HTTP
     * status nor error.type can be recovered. The classifier recognizes exactly this structure and nothing else.
     */
    @Test
    @DisplayName("H-15: a JSON error body without a status field surfaces as a bare NullPointerException from the translator, recognized as the client translation failure")
    void translatorNpeWhenBodyHasNoStatusField() throws Exception {
        for (String body : new String[]{"{\"error\":\"Unauthorized\"}", "{\"error\":{\"type\":\"security_exception\",\"reason\":\"x\"}}"}) {
            Throwable failure = fail(new Answer(401, "application/json", body));
            OpenSearchFailureClassifier.Classification classification = OpenSearchFailureClassifier.classify(failure);
            System.out.println("EVIDENCE stub 401 body='" + body + "' -> " + failure.getClass().getName()
                    + " frame0=" + failure.getStackTrace()[0] + " cause=" + failure.getCause()
                    + " suppressed=" + failure.getSuppressed().length + " classification=" + classification);
            assertThat(failure).isInstanceOf(NullPointerException.class);
            assertThat(failure.getStackTrace()[0].getClassName()).isEqualTo(OpenSearchFailureClassifier.CLIENT_TRANSLATOR_CLASS);
            assertThat(failure.getCause()).isNull();
            assertThat(failure.getSuppressed()).isEmpty();
            assertThat(classification).isEqualTo(new OpenSearchFailureClassifier.Classification(OpenSearchFailureClassifier.Kind.CLIENT_TRANSLATION_FAILURE, null, null));
        }
    }

    @Test
    @DisplayName("invalid JSON body: HTTP fallback by status")
    void invalidJson() throws Exception {
        check(new Answer(403, "application/json", "{not json"), 403, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
        check(new Answer(400, "application/json", "{not json"), 400, null, OpenSearchFailureClassifier.Kind.PERMANENT);
        check(new Answer(503, "application/json", "{not json"), 503, null, OpenSearchFailureClassifier.Kind.TRANSIENT);
    }

    @Test
    @DisplayName("proxy-style answers (empty 503/429/408, HTML 502/504): transient by HTTP status")
    void proxyStyleTransient() throws Exception {
        check(new Answer(503, null, ""), 503, null, OpenSearchFailureClassifier.Kind.TRANSIENT);
        check(new Answer(429, null, ""), 429, null, OpenSearchFailureClassifier.Kind.TRANSIENT);
        check(new Answer(408, null, ""), 408, null, OpenSearchFailureClassifier.Kind.TRANSIENT);
        check(new Answer(502, "text/html", "<html>Bad Gateway</html>"), 502, null, OpenSearchFailureClassifier.Kind.TRANSIENT);
        check(new Answer(504, "text/html", "<html>Gateway Timeout</html>"), 504, null, OpenSearchFailureClassifier.Kind.TRANSIENT);
    }

    @Test
    @DisplayName("a plain-text body that merely mentions cluster_block_exception does NOT make a 403 transient")
    void messageTextNeverDecides() throws Exception {
        check(new Answer(403, "text/plain", "OpenSearch exception [type=cluster_block_exception, reason=forged]"),
                403, null, OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
    }

    @Test
    @DisplayName("JSON error body from a proxy: type is taken from error.type when present")
    void jsonBodyWithType() throws Exception {
        check(new Answer(403, "application/json",
                        "{\"error\":{\"type\":\"cluster_block_exception\",\"reason\":\"blocked\"},\"status\":403}"),
                403, "cluster_block_exception", OpenSearchFailureClassifier.Kind.TRANSIENT);
        check(new Answer(403, "application/json",
                        "{\"error\":{\"type\":\"security_exception\",\"reason\":\"no permissions\"},\"status\":403}"),
                403, "security_exception", OpenSearchFailureClassifier.Kind.ACCESS_DENIED);
        check(new Answer(429, "application/json",
                        "{\"error\":{\"type\":\"cluster_block_exception\",\"reason\":\"flood stage\"},\"status\":429}"),
                429, "cluster_block_exception", OpenSearchFailureClassifier.Kind.TRANSIENT);
    }

    @Test
    @DisplayName("connection refused: no HTTP status, nothing extracted, transient; the original failure is the I/O error")
    void connectionRefused() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();   // never started, nothing listens on it afterwards
        server.stop(0);
        Throwable failure = run("http://127.0.0.1:" + port);
        OpenSearchFailureClassifier.Classification classification = OpenSearchFailureClassifier.classify(failure);
        System.out.println("EVIDENCE stub connection-refused -> " + failure.getClass().getName()
                + " cause=" + (failure.getCause() == null ? null : failure.getCause().getClass().getName())
                + " classification=" + classification);
        assertThat(classification).isEqualTo(new OpenSearchFailureClassifier.Classification(OpenSearchFailureClassifier.Kind.TRANSIENT, null, null));
        Throwable root = failure;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertThat(root).isInstanceOf(java.io.IOException.class);
    }
}
