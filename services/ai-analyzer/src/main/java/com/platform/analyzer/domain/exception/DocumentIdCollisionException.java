package com.platform.analyzer.domain.exception;

import java.util.List;

/**
 * Two different analyses were given the same document identifier. Carries the identifier and the
 * NAMES of the differing fields; field values are never included (they may contain model output).
 */
public class DocumentIdCollisionException extends PermanentPersistenceException {

    private final String documentId;
    private final List<String> differingFields;

    public DocumentIdCollisionException(String documentId, List<String> differingFields) {
        super("Document id collision for '" + documentId + "' on fields " + differingFields);
        this.documentId = documentId;
        this.differingFields = List.copyOf(differingFields);
    }

    public String getDocumentId() {
        return documentId;
    }

    public List<String> getDifferingFields() {
        return differingFields;
    }
}
