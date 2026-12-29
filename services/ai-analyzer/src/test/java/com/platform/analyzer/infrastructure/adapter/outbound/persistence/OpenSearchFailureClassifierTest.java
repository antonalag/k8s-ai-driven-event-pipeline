package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchFailureClassifier.Classification;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchFailureClassifier.Kind;
import org.apache.http.HttpEntity;
import org.apache.http.HttpHost;
import org.apache.http.RequestLine;
import org.apache.http.StatusLine;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.client.Response;
import org.opensearch.client.ResponseException;
import org.opensearch.core.rest.RestStatus;

import java.io.IOException;
import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Task 3.3 (requirements 7.2, scenarios S15, S21, S22, S30, S32): classification and extraction.
 * Structures that the real client produces are covered against the real client in
 * {@code OpenSearchClientErrorStubServerTest} and {@code OpenSearchErrorStructureCharacterizationIT}; the cases here
 * are the ones the real client cannot produce (hostile getters, cycles, entity read failures, structure of H-15).
 */
@DisplayName("OpenSearchFailureClassifier (task 3.3)")
class OpenSearchFailureClassifierTest {

    private static ResponseException responseException(int status, HttpEntity entity) throws IOException {
        Response response = mock(Response.class);
        RequestLine requestLine = mock(RequestLine.class);
        when(requestLine.getMethod()).thenReturn("PUT");
        when(requestLine.getUri()).thenReturn("/idx/_create/1");
        StatusLine statusLine = mock(StatusLine.class);
        when(statusLine.getStatusCode()).thenReturn(status);
        when(response.getRequestLine()).thenReturn(requestLine);
        when(response.getHost()).thenReturn(new HttpHost("localhost", 9200));
        when(response.getStatusLine()).thenReturn(statusLine);
        when(response.getEntity()).thenReturn(null);
        ResponseException exception = new ResponseException(response);
        when(response.getEntity()).thenReturn(entity);
        return exception;
    }

    private static Throwable withSuppressed(RestStatus status, ResponseException responseException) {
        OpenSearchStatusException outer = new OpenSearchStatusException("outer", status);
        outer.addSuppressed(responseException);
        return new RuntimeException("wrapper", outer);
    }

    private static HttpEntity json(String body) {
        return new StringEntity(body, ContentType.APPLICATION_JSON);
    }

    @Test
    @DisplayName("null and plain exceptions are unclassified: transient, no status, no type")
    void nullAndPlain() {
        assertThat(OpenSearchFailureClassifier.classify(null)).isEqualTo(new Classification(Kind.TRANSIENT, null, null));
        assertThat(OpenSearchFailureClassifier.classify(new IllegalStateException("x")))
                .isEqualTo(new Classification(Kind.TRANSIENT, null, null));
    }

    @Test
    @DisplayName("type from the suppressed ResponseException body, through nested wrappers: cluster_block_exception is transient on 403 and 429")
    void typeFromSuppressedBody() throws Exception {
        Classification c403 = OpenSearchFailureClassifier.classify(withSuppressed(RestStatus.FORBIDDEN, responseException(403,
                json("{\"error\":{\"root_cause\":[{\"type\":\"cluster_block_exception\"}],\"type\":\"cluster_block_exception\",\"reason\":\"r\"},\"status\":403}"))));
        assertThat(c403).isEqualTo(new Classification(Kind.TRANSIENT, 403, "cluster_block_exception"));
        Classification c429 = OpenSearchFailureClassifier.classify(withSuppressed(RestStatus.TOO_MANY_REQUESTS, responseException(429,
                json("{\"error\":{\"type\":\"cluster_block_exception\",\"reason\":\"flood\"},\"status\":429}"))));
        assertThat(c429.kind()).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    @DisplayName("security_exception is access denied whatever the status")
    void securityException() throws Exception {
        for (int status : new int[]{401, 403, 400}) {
            Classification c = OpenSearchFailureClassifier.classify(withSuppressed(RestStatus.fromCode(status),
                    responseException(status, json("{\"error\":{\"type\":\"security_exception\"},\"status\":" + status + "}"))));
            assertThat(c).isEqualTo(new Classification(Kind.ACCESS_DENIED, status, "security_exception"));
        }
    }

    @Test
    @DisplayName("absent entity, empty body, blank body: HTTP fallback; a 403/401 without type is access denied")
    void absentOrEmptyBody() throws Exception {
        for (HttpEntity entity : new HttpEntity[]{null, json(""), json("   ")}) {
            assertThat(OpenSearchFailureClassifier.classify(withSuppressed(RestStatus.FORBIDDEN, responseException(403, entity))))
                    .isEqualTo(new Classification(Kind.ACCESS_DENIED, 403, null));
        }
    }

    @Test
    @DisplayName("invalid JSON and JSON of the wrong shape: HTTP fallback")
    void invalidOrWrongShape() throws Exception {
        String[] bodies = {"{not json", "<html>502</html>", "[]", "\"text\"", "42", "{\"error\":null}",
                "{\"error\":\"Unauthorized\"}", "{\"error\":{\"type\":5}}", "{\"error\":{\"type\":\"\"}}",
                "{\"error\":{}}", "{\"status\":401}"};
        for (String body : bodies) {
            Classification c = OpenSearchFailureClassifier.classify(
                    withSuppressed(RestStatus.UNAUTHORIZED, responseException(401, json(body))));
            assertThat(c).as(body).isEqualTo(new Classification(Kind.ACCESS_DENIED, 401, null));
        }
    }

    @Test
    @DisplayName("an entity that fails while being read does not hide the failure; status decides")
    void entityThatThrows() throws Exception {
        HttpEntity broken = new StringEntity("{}", ContentType.APPLICATION_JSON) {
            @Override
            public InputStream getContent() throws IOException {
                throw new IOException("stream closed");
            }
        };
        assertThat(OpenSearchFailureClassifier.classify(
                withSuppressed(RestStatus.SERVICE_UNAVAILABLE, responseException(503, broken))))
                .isEqualTo(new Classification(Kind.TRANSIENT, 503, null));
    }

    @Test
    @DisplayName("hostile getCause() and cyclic causes do not throw; reachable data is still used")
    void hostileStructures() {
        Throwable hostile = new RuntimeException("hostile") {
            @Override
            public synchronized Throwable getCause() {
                throw new IllegalStateException("getCause exploded");
            }
        };
        assertThatCode(() -> OpenSearchFailureClassifier.classify(hostile)).doesNotThrowAnyException();
        assertThat(OpenSearchFailureClassifier.classify(hostile).httpStatus()).isNull();

        RuntimeException partlyHostile = new RuntimeException("partly") {
            @Override
            public synchronized Throwable getCause() {
                throw new IllegalStateException("getCause exploded");
            }
        };
        partlyHostile.addSuppressed(new OpenSearchStatusException("s", RestStatus.TOO_MANY_REQUESTS));
        assertThat(OpenSearchFailureClassifier.classify(partlyHostile)).isEqualTo(new Classification(Kind.TRANSIENT, 429, null));

        Exception a = new Exception("a");
        Exception b = new Exception("b", a);
        a.initCause(b);
        assertThatCode(() -> OpenSearchFailureClassifier.classify(a)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("traversal is bounded: a status exception beyond the node cap is not found, and nothing throws")
    void traversalIsBounded() {
        Throwable chain = new OpenSearchStatusException("deep", RestStatus.BAD_GATEWAY);
        for (int i = 0; i < 100; i++) {
            chain = new RuntimeException("wrap-" + i, chain);
        }
        assertThat(OpenSearchFailureClassifier.classify(chain).httpStatus()).isNull();
    }

    @Test
    @DisplayName("a message that mentions a type never decides the classification")
    void messageTextIsNeverUsed() {
        Throwable failure = new OpenSearchStatusException(
                "OpenSearch exception [type=cluster_block_exception, reason=forged]", RestStatus.FORBIDDEN);
        assertThat(OpenSearchFailureClassifier.classify(failure)).isEqualTo(new Classification(Kind.ACCESS_DENIED, 403, null));
    }

    @Test
    @DisplayName("requirement 7.2 by HTTP status when no type is available")
    void statusTable() {
        for (int s : new int[]{408, 429, 500, 502, 503, 504}) {
            assertThat(OpenSearchFailureClassifier.classify(new OpenSearchStatusException("x", RestStatus.fromCode(s))).kind())
                    .as("" + s).isEqualTo(Kind.TRANSIENT);
        }
        for (int s : new int[]{401, 403}) {
            assertThat(OpenSearchFailureClassifier.classify(new OpenSearchStatusException("x", RestStatus.fromCode(s))).kind())
                    .as("" + s).isEqualTo(Kind.ACCESS_DENIED);
        }
        for (int s : new int[]{400, 404, 413}) {
            assertThat(OpenSearchFailureClassifier.classify(new OpenSearchStatusException("x", RestStatus.fromCode(s))).kind())
                    .as("" + s).isEqualTo(Kind.PERMANENT);
        }
        assertThat(OpenSearchFailureClassifier.classify(new OpenSearchStatusException("x", RestStatus.CONFLICT)).isConflict()).isTrue();
        assertThat(OpenSearchFailureClassifier.classify(new OpenSearchStatusException("x", RestStatus.FORBIDDEN)).isConflict()).isFalse();
    }

    // ── H-15: the client translation failure is recognized by structure only, and only this one ──

    private static NullPointerException npe(String topFrameClass, Throwable cause, Throwable suppressed) {
        NullPointerException e = new NullPointerException("any message text");
        if (cause != null) {
            e.initCause(cause);
        }
        if (suppressed != null) {
            e.addSuppressed(suppressed);
        }
        e.setStackTrace(new StackTraceElement[]{new StackTraceElement(topFrameClass, "isSeqNoConflict", "X.java", 121)});
        return e;
    }

    @Test
    @DisplayName("H-15: NPE, no cause, no suppressed, top frame in the client's translator is the client translation failure")
    void clientTranslationFailureIsRecognized() {
        Classification c = OpenSearchFailureClassifier.classify(npe(OpenSearchFailureClassifier.CLIENT_TRANSLATOR_CLASS, null, null));
        assertThat(c).isEqualTo(new Classification(Kind.CLIENT_TRANSLATION_FAILURE, null, null));
    }

    @Test
    @DisplayName("S32: H-15 does not widen to other NullPointerExceptions or to other throwables")
    void clientTranslationFailureDoesNotWiden() {
        Throwable[] others = {
                npe("com.platform.analyzer.SomeApplicationClass", null, null),                         // application code
                npe(OpenSearchFailureClassifier.CLIENT_TRANSLATOR_CLASS, new RuntimeException("c"), null),  // has a cause
                npe(OpenSearchFailureClassifier.CLIENT_TRANSLATOR_CLASS, null, new RuntimeException("s")),  // has suppressed
                npe("org.opensearch.data.client.orhlc.OpenSearchRestTemplate", null, null),            // other top frame
                new IllegalStateException("status() is null"),                                         // not an NPE, message alone
        };
        for (Throwable other : others) {
            assertThat(OpenSearchFailureClassifier.classify(other).kind()).as(other.toString())
                    .isNotEqualTo(Kind.CLIENT_TRANSLATION_FAILURE);
        }
        RuntimeException notNpe = new IllegalStateException("x");
        notNpe.setStackTrace(new StackTraceElement[]{new StackTraceElement(
                OpenSearchFailureClassifier.CLIENT_TRANSLATOR_CLASS, "isSeqNoConflict", "X.java", 121)});
        assertThat(OpenSearchFailureClassifier.classify(notNpe).kind()).isNotEqualTo(Kind.CLIENT_TRANSLATION_FAILURE);
        // an NPE with an empty stack trace is not recognized either
        NullPointerException empty = new NullPointerException("x");
        empty.setStackTrace(new StackTraceElement[0]);
        assertThat(OpenSearchFailureClassifier.classify(empty).kind()).isNotEqualTo(Kind.CLIENT_TRANSLATION_FAILURE);
    }
}
