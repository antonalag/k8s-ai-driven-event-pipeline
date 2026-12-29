package com.platform.analyzer.infrastructure.adapter.inbound.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException;
import com.platform.analyzer.domain.exception.AnalysisNotFoundException;
import com.platform.analyzer.domain.port.inbound.DismissAnalysisUseCase;
import com.platform.analyzer.infrastructure.adapter.inbound.web.controller.AnalysisDismissalController;
import com.platform.analyzer.infrastructure.adapter.inbound.web.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.elasticsearch.UncategorizedElasticsearchException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * Task 1.5 (opensearch-persistence-reliability, requirement 10.6, V11, KL-3): characterization of the
 * HTTP response of {@code POST /api/v1/analyses/{id}/dismiss} when the use case throws something that no
 * {@code @ExceptionHandler} handles, as a persistence failure would today.
 *
 * <p>It runs a real embedded servlet container (not MockMvc, which would hide the error dispatch) with the
 * real {@link GlobalExceptionHandler}, the real controller and the application's own
 * {@code application.properties}. It RECORDS current behavior; it does not assert that the behavior is
 * desirable. After the implementation the same test must pass unchanged: the new persistence exception
 * types must not change these responses (they extend no class with a handler).
 */
@SpringBootTest(
        classes = RestFailureCharacterizationTest.WebSlice.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("REST dismiss: HTTP response to unhandled failures (task 1.5)")
class RestFailureCharacterizationTest {

    @Configuration
    @ImportAutoConfiguration({
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class})
    @Import({AnalysisDismissalController.class, GlobalExceptionHandler.class})
    static class WebSlice {
    }

    @LocalServerPort
    private int port;

    @MockBean
    private DismissAnalysisUseCase useCase;

    @Autowired
    private ObjectMapper mapper;

    private record Observed(int status, String contentType, JsonNode body, String raw) {
    }

    private Observed dismiss(String id) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/analyses/" + id + "/dismiss"))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        return new Observed(response.statusCode(), contentType, mapper.readTree(response.body()), response.body());
    }

    private void assertFrameworkDefault500(Observed observed, String secret) {
        assertThat(observed.status()).isEqualTo(500);
        assertThat(observed.contentType()).startsWith("application/json");
        assertThat(observed.body().has("status")).isTrue();
        assertThat(observed.body().get("status").asInt()).isEqualTo(500);
        // Not an RFC 7807 problem produced by GlobalExceptionHandler.
        assertThat(observed.body().has("type")).isFalse();
        assertThat(observed.body().has("title")).isFalse();
        // The exception message is not leaked.
        assertThat(observed.raw()).doesNotContain(secret);
    }

    @Test
    @DisplayName("unhandled RuntimeException -> framework default 500")
    void runtimeException() throws Exception {
        when(useCase.dismiss(anyString(), any())).thenThrow(new RuntimeException("secret-runtime-detail"));
        assertFrameworkDefault500(dismiss("doc-1"), "secret-runtime-detail");
    }

    @Test
    @DisplayName("Spring Data UncategorizedElasticsearchException (what the OpenSearch template throws today) -> framework default 500")
    void uncategorizedElasticsearchException() throws Exception {
        when(useCase.dismiss(anyString(), any())).thenThrow(
                new UncategorizedElasticsearchException("secret-os-detail", new RuntimeException("cause")));
        assertFrameworkDefault500(dismiss("doc-2"), "secret-os-detail");
    }

    @Test
    @DisplayName("DataAccessResourceFailureException (connection-level failure) -> framework default 500")
    void dataAccessResourceFailure() throws Exception {
        when(useCase.dismiss(anyString(), any())).thenThrow(new DataAccessResourceFailureException("secret-down-detail"));
        assertFrameworkDefault500(dismiss("doc-3"), "secret-down-detail");
    }

    @Test
    @DisplayName("OptimisticLockingFailureException (stale seq_no/primary_term) -> framework default 500")
    void optimisticLockingFailure() throws Exception {
        when(useCase.dismiss(anyString(), any())).thenThrow(new OptimisticLockingFailureException("secret-lock-detail"));
        assertFrameworkDefault500(dismiss("doc-4"), "secret-lock-detail");
    }

    @Test
    @DisplayName("Control: existing handlers keep answering 404 and 409 as RFC 7807")
    void businessErrorsKeepTheirMappings() throws Exception {
        doThrow(new AnalysisNotFoundException("doc-5")).when(useCase).dismiss(anyString(), any());
        Observed notFound = dismiss("doc-5");
        assertThat(notFound.status()).isEqualTo(404);
        assertThat(notFound.body().get("title").asText()).isEqualTo("Analysis Not Found");

        doThrow(new AnalysisAlreadyResolvedException("doc-6", "DISMISSED")).when(useCase).dismiss(anyString(), any());
        Observed conflict = dismiss("doc-6");
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.body().has("title")).isTrue();
    }
}
