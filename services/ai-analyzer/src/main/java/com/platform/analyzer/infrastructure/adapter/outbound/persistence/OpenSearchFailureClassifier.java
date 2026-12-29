package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpEntity;
import org.apache.http.util.EntityUtils;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.client.Response;
import org.opensearch.client.ResponseException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * The only place that reads HTTP status and OpenSearch error types out of what the service's client
 * ({@code OpenSearchRestTemplate} over {@code RestHighLevelClient}) throws.
 *
 * <p><b>Where the data is.</b> The status is {@link OpenSearchStatusException#status()}. The error type is not an
 * attribute of any exception object; it is the top-level {@code error.type} of the JSON body of the
 * {@link ResponseException} that the client attaches to the {@code OpenSearchStatusException} as a suppressed
 * exception. Message text is never inspected.
 *
 * <p><b>Robustness.</b> {@link #classify} never throws and never replaces the original failure; it walks causes and
 * suppressed throwables breadth first with an identity-based visited set and a node cap, guards every accessor,
 * and falls back to the HTTP status when no type can be read (absent, empty, non-JSON or wrongly shaped body).
 *
 * <p><b>Client translation failure (H-15).</b> A {@link NullPointerException} with no cause, no suppressed
 * exceptions and a top stack frame in {@code OpenSearchExceptionTranslator} (spring-data-opensearch) is what the client
 * throws when a JSON error body lacks a numeric {@code status}; status and type are then unrecoverable. It is the only
 * {@code NullPointerException} given this meaning.
 */
final class OpenSearchFailureClassifier {

    /** What the failure means for the caller. */
    enum Kind {
        /** Repeating may succeed. */
        TRANSIENT,
        /** Repeating cannot succeed. */
        PERMANENT,
        /** Authentication or authorization (a configuration problem); permanent. */
        ACCESS_DENIED,
        /** H-15: the client's translator failed; unclassified, handled as transient. */
        CLIENT_TRANSLATION_FAILURE
    }

    /** HTTP status and error type when available ({@code null} otherwise). */
    record Classification(Kind kind, Integer httpStatus, String errorType) {

        /** On a CREATE, every 409 is a version conflict (duplicate or collision). */
        boolean isConflict() {
            return httpStatus != null && httpStatus == 409;
        }
    }

    static final String CLIENT_TRANSLATOR_CLASS = "org.opensearch.data.client.orhlc.OpenSearchExceptionTranslator";

    private static final int MAX_NODES = 32;
    private static final int MAX_BODY_CHARS = 65_536;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OpenSearchFailureClassifier() {
    }

    /** Never throws. */
    static Classification classify(Throwable failure) {
        try {
            if (isClientTranslationFailure(failure)) {
                return new Classification(Kind.CLIENT_TRANSLATION_FAILURE, null, null);
            }
            Integer status = null;
            String type = null;
            Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            ArrayDeque<Throwable> queue = new ArrayDeque<>();
            if (failure != null) {
                queue.add(failure);
            }
            int visited = 0;
            while (!queue.isEmpty() && visited < MAX_NODES) {
                Throwable current = queue.poll();
                if (current == null || !seen.add(current)) {
                    continue;
                }
                visited++;
                if (current instanceof OpenSearchStatusException ose && status == null) {
                    status = statusOf(ose);
                }
                if (current instanceof ResponseException re) {
                    Response response = responseOf(re);
                    if (response != null) {
                        if (status == null) {
                            status = codeOf(response);
                        }
                        if (type == null) {
                            type = errorTypeOf(response);
                        }
                    }
                }
                enqueueCause(queue, current);
                enqueueSuppressed(queue, current);
            }
            return new Classification(decide(type, status), status, type);
        } catch (Throwable ignored) {
            return new Classification(Kind.TRANSIENT, null, null);
        }
    }

    /** Type first, then HTTP status (requirement 7.2). */
    private static Kind decide(String type, Integer status) {
        if ("cluster_block_exception".equals(type)) {
            return Kind.TRANSIENT;
        }
        if ("security_exception".equals(type)) {
            return Kind.ACCESS_DENIED;
        }
        if (status == null) {
            return Kind.TRANSIENT;
        }
        if (status == 401 || status == 403) {
            return Kind.ACCESS_DENIED;
        }
        if (status == 408 || status == 429 || status >= 500) {
            return Kind.TRANSIENT;
        }
        if (status == 400 || status == 404 || status == 413) {
            return Kind.PERMANENT;
        }
        return Kind.TRANSIENT;
    }

    /** Structure only: type, no cause, no suppressed, top frame class. Never the message. */
    static boolean isClientTranslationFailure(Throwable failure) {
        try {
            if (!(failure instanceof NullPointerException) || failure.getCause() != null
                    || failure.getSuppressed().length != 0) {
                return false;
            }
            StackTraceElement[] trace = failure.getStackTrace();
            return trace.length > 0 && CLIENT_TRANSLATOR_CLASS.equals(trace[0].getClassName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ── guarded accessors ─────────────────────────────────────────────────────

    private static void enqueueCause(ArrayDeque<Throwable> queue, Throwable current) {
        try {
            Throwable cause = current.getCause();
            if (cause != null) {
                queue.add(cause);
            }
        } catch (Throwable ignored) {
            // a hostile getCause() must not hide the original failure
        }
    }

    private static void enqueueSuppressed(ArrayDeque<Throwable> queue, Throwable current) {
        try {
            for (Throwable suppressed : current.getSuppressed()) {
                queue.add(suppressed);
            }
        } catch (Throwable ignored) {
            // idem
        }
    }

    private static Integer statusOf(OpenSearchStatusException e) {
        try {
            return e.status().getStatus();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Response responseOf(ResponseException e) {
        try {
            return e.getResponse();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer codeOf(Response response) {
        try {
            return response.getStatusLine().getStatusCode();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String errorTypeOf(Response response) {
        try {
            HttpEntity entity = response.getEntity();
            if (entity == null) {
                return null;
            }
            String body = EntityUtils.toString(entity, StandardCharsets.UTF_8);
            if (body == null || body.isBlank()) {
                return null;
            }
            if (body.length() > MAX_BODY_CHARS) {
                body = body.substring(0, MAX_BODY_CHARS);
            }
            JsonNode root = MAPPER.readTree(body);
            if (root == null || !root.isObject()) {
                return null;
            }
            JsonNode error = root.get("error");
            if (error == null || !error.isObject()) {
                return null;
            }
            JsonNode type = error.get("type");
            return (type != null && type.isTextual() && !type.asText().isBlank()) ? type.asText() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
