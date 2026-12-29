package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchFailureClassifier.Classification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns a failure of the OpenSearch client into the domain's Transient / Permanent exceptions, keeping the original
 * failure as cause, and logs it once at the adapter boundary. Logs never contain bodies, credentials or exception messages.
 */
final class OpenSearchFailureTranslator {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchFailureTranslator.class);

    private OpenSearchFailureTranslator() {
    }

    static RuntimeException translate(String operation, String analysisId, RuntimeException failure) {
        Classification c = OpenSearchFailureClassifier.classify(failure);
        switch (c.kind()) {
            case CLIENT_TRANSLATION_FAILURE -> {
                log.warn("{\"event\":\"opensearch_client_translation_failure\",\"operation\":\"{}\",\"analysisId\":\"{}\","
                                + "\"exception\":\"{}\",\"topFrame\":\"{}\",\"httpStatus\":\"unavailable\","
                                + "\"classification\":\"unclassified-transient\"}",
                        json(operation), json(analysisId), failure.getClass().getSimpleName(), json(topFrame(failure)));
                return new TransientPersistenceException(
                        "OpenSearch client translation failure (HTTP status unavailable) during " + operation, failure);
            }
            case ACCESS_DENIED -> {
                log.error("[PERSISTENCE-ACCESS-DENIED] operation={} analysisId={} httpStatus={} errorType={} "
                        + "(authentication/authorization problem: check the OpenSearch credentials and roles)",
                        operation, analysisId, c.httpStatus(), c.errorType());
                return new PersistenceAccessDeniedException(
                        "OpenSearch denied access during " + operation + " (HTTP " + c.httpStatus() + ")", failure);
            }
            case PERMANENT -> {
                log.error("[PERSISTENCE] permanent failure operation={} analysisId={} httpStatus={} errorType={}",
                        operation, analysisId, c.httpStatus(), c.errorType());
                return new PermanentPersistenceException(
                        "OpenSearch rejected " + operation + " (HTTP " + c.httpStatus() + ")", failure);
            }
            default -> {
                log.warn("[PERSISTENCE] transient failure operation={} analysisId={} httpStatus={} errorType={} exception={}",
                        operation, analysisId, c.httpStatus(), c.errorType(), failure.getClass().getSimpleName());
                return new TransientPersistenceException(
                        "OpenSearch " + operation + " failed transiently"
                                + (c.httpStatus() != null ? " (HTTP " + c.httpStatus() + ")" : ""), failure);
            }
        }
    }

    private static String topFrame(Throwable failure) {
        StackTraceElement[] trace = failure.getStackTrace();
        if (trace.length == 0) {
            return "unknown";
        }
        StackTraceElement top = trace[0];
        return top.getClassName() + "#" + top.getMethodName() + ":" + top.getLineNumber();
    }

    private static String json(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
