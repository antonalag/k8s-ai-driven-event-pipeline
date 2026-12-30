package com.platform.analyzer.infrastructure.integration;

import ch.qos.logback.classic.Level;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchAnalysisRepository;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.SpringDataAiAnalysisRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Failure classification against the REAL client stack: the production {@link OpenSearchAnalysisRepository} on
 * {@code OpenSearchRestTemplate} (the service's auto-configuration), answered by a minimal HTTP server with canned
 * status/body pairs. Shows that failures are classified, propagated typed with the original failure as cause,
 * attempted exactly once, and that the client translation failure is limited to the translator. No Docker needed.
 */
@DisplayName("OpenSearchAnalysisRepository against the real client with canned failures")
class OpenSearchAnalysisRepositoryClientFailureTest {

    private static final String SECRET_BODY_MARKER = "secret-body-marker";

    private record Answer(int status, String contentType, String body) {
    }

    private record Outcome(Throwable failure, int requests) {
    }

    private static PersistableAnalysis persistable() {
        return PersistableAnalysis.fromEvent(new AiAnalysisEvent(
                "chaos-crashloop-pod", "chaos-validation", "CRITICAL_FAILURE", "root cause",
                List.of("kubectl get pods"), List.of("describe_pod"), true, "llama3.1",
                Instant.parse("2026-07-30T10:15:30.123456789Z"), Instant.parse("2026-07-30T10:15:29.500Z")));
    }

    private static Outcome saveAgainst(Answer answer) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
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
            return saveAt("http://127.0.0.1:" + server.getAddress().getPort(), requests);
        } finally {
            server.stop(0);
        }
    }

    private static Outcome saveAt(String uri, AtomicInteger requests) {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        OpenSearchClientTestSupport.runner(uri, null, null, false).run(context -> {
            OpenSearchAnalysisRepository repository = new OpenSearchAnalysisRepository(
                    context.getBean(ElasticsearchOperations.class), mock(SpringDataAiAnalysisRepository.class));
            try {
                repository.saveIfAbsent(persistable());
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        assertThat(thrown.get()).as("the repository must propagate the failure").isNotNull();
        return new Outcome(thrown.get(), requests.get());
    }

    private static final String TRANSLATOR = "com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchFailureTranslator";

    @Test
    @DisplayName("transient answers (503, 429, 502 with HTML, cluster block 403 JSON) -> TransientPersistenceException, one request, cause kept")
    void transientAnswers() throws Exception {
        Answer[] answers = {
                new Answer(503, null, ""),
                new Answer(429, null, ""),
                new Answer(502, "text/html", "<html>Bad Gateway</html>"),
                new Answer(403, "application/json",
                        "{\"error\":{\"type\":\"cluster_block_exception\",\"reason\":\"blocked\"},\"status\":403}")};
        for (Answer answer : answers) {
            Outcome outcome = saveAgainst(answer);
            assertThat(outcome.failure()).as("" + answer.status()).isInstanceOf(TransientPersistenceException.class);
            assertThat(outcome.failure().getCause()).isNotNull();
            assertThat(outcome.requests()).as("single attempt for " + answer.status()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("401 and 403 without a cluster block type -> PersistenceAccessDeniedException (permanent); the log has a marker and no body")
    void accessDenied() throws Exception {
        try (LogCapture logs = new LogCapture(TRANSLATOR)) {
            for (Answer answer : new Answer[]{
                    new Answer(401, "text/plain", "Unauthorized " + SECRET_BODY_MARKER),
                    new Answer(403, null, ""),
                    new Answer(403, "application/json",
                            "{\"error\":{\"type\":\"security_exception\",\"reason\":\"" + SECRET_BODY_MARKER + "\"},\"status\":403}")}) {
                Outcome outcome = saveAgainst(answer);
                assertThat(outcome.failure()).as("" + answer.status()).isInstanceOf(PersistenceAccessDeniedException.class)
                        .isInstanceOf(PermanentPersistenceException.class);
                assertThat(outcome.requests()).isEqualTo(1);
            }
            assertThat(logs.messages(Level.ERROR)).hasSize(3).allMatch(m -> m.contains("[PERSISTENCE-ACCESS-DENIED]"));
            assertThat(logs.events()).noneMatch(e -> e.getFormattedMessage().contains(SECRET_BODY_MARKER));
        }
    }

    @Test
    @DisplayName("400 -> PermanentPersistenceException; connection refused -> TransientPersistenceException")
    void permanentAndConnectionFailures() throws Exception {
        Outcome bad = saveAgainst(new Answer(400, "application/json",
                "{\"error\":{\"type\":\"mapper_parsing_exception\",\"reason\":\"x\"},\"status\":400}"));
        assertThat(bad.failure()).isInstanceOf(PermanentPersistenceException.class)
                .isNotInstanceOf(PersistenceAccessDeniedException.class);
        assertThat(bad.requests()).isEqualTo(1);

        HttpServer closed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = closed.getAddress().getPort();
        closed.stop(0);
        Outcome refused = saveAt("http://127.0.0.1:" + port, new AtomicInteger());
        assertThat(refused.failure()).isInstanceOf(TransientPersistenceException.class);
    }

    @Test
    @DisplayName("JSON error body without status -> the translator's NullPointerException -> TransientPersistenceException with it as cause, one request, one WARN with the diagnostic fields and nothing else")
    void clientTranslationFailure() throws Exception {
        try (LogCapture logs = new LogCapture(TRANSLATOR)) {
            Outcome outcome = saveAgainst(new Answer(401, "application/json",
                    "{\"error\":\"" + SECRET_BODY_MARKER + "\"}"));

            assertThat(outcome.failure()).isInstanceOf(TransientPersistenceException.class)
                    .isNotInstanceOf(PermanentPersistenceException.class);
            assertThat(outcome.failure().getCause()).isInstanceOf(NullPointerException.class);
            assertThat(outcome.failure().getCause().getCause()).isNull();
            assertThat(outcome.requests()).as("no second call to learn the status").isEqualTo(1);

            List<String> warnings = logs.messages(Level.WARN);
            assertThat(warnings).hasSize(1);
            String event = warnings.get(0);
            assertThat(event).contains("\"event\":\"opensearch_client_translation_failure\"",
                    "\"operation\":\"saveIfAbsent\"",
                    "\"analysisId\":\"chaos-crashloop-pod-1785406530123\"",
                    "\"exception\":\"NullPointerException\"",
                    "OpenSearchExceptionTranslator#",
                    "\"httpStatus\":\"unavailable\"",
                    "\"classification\":\"unclassified-transient\"");
            assertThat(event).doesNotContain(SECRET_BODY_MARKER).doesNotContain("Cannot invoke");
            assertThat(logs.events(Level.ERROR)).isEmpty();
        }
    }
}
