package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.AiAnalysisView;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import org.springframework.data.annotation.Id;
import org.springframework.data.elasticsearch.annotations.Document;
import org.springframework.data.elasticsearch.annotations.Field;
import org.springframework.data.elasticsearch.annotations.FieldType;
import org.springframework.data.elasticsearch.core.query.SeqNoPrimaryTerm;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenSearch document entity representing a persisted AI analysis report.
 */
@Document(indexName = "ai-analysis-reports")
public class AiAnalysisDocument {

    @Id
    private String id;

    @Field(type = FieldType.Keyword)
    private String podName;

    @Field(type = FieldType.Keyword)
    private String namespace;

    @Field(type = FieldType.Keyword)
    private String verdict;

    @Field(type = FieldType.Text)
    private String rootCauseAnalysis;

    @Field(type = FieldType.Text)
    private List<String> recommendedActions;

    @Field(type = FieldType.Keyword)
    private List<String> mcpToolsUsed;

    @Field(type = FieldType.Boolean)
    private boolean mcpContextAvailable;

    @Field(type = FieldType.Object)
    private Map<String, String> labels;

    @Field(type = FieldType.Date)
    private Instant analyzedAt;

    @Field(type = FieldType.Date)
    private Instant sourceEventTimestamp;

    @Field(type = FieldType.Keyword)
    private String status;

    @Field(type = FieldType.Date)
    private Instant resolvedAt;

    @Field(type = FieldType.Text)
    private String resolutionReason;

    @Field(type = FieldType.Keyword)
    private String modelUsed;

    /**
     * Document version (_seq_no/_primary_term) as read; not part of _source. When present on save it makes the write
     * conditional on that version (optimistic concurrency). Null on documents built for creation.
     */
    private SeqNoPrimaryTerm seqNoPrimaryTerm;

    public AiAnalysisDocument() {}

    /**
     * Builds the document of a persistable analysis. Identity and timestamps come from the record; no clock is read.
     */
    public static AiAnalysisDocument from(PersistableAnalysis persistable) {
        AiAnalysis analysis = persistable.analysis();
        AiAnalysisDocument doc = new AiAnalysisDocument();
        doc.id = persistable.id().value();
        doc.analyzedAt = persistable.analyzedAt();
        doc.sourceEventTimestamp = persistable.sourceEventTimestamp();
        doc.podName = analysis.podName();
        doc.namespace = analysis.namespace();
        doc.verdict = analysis.verdict();
        doc.rootCauseAnalysis = analysis.rootCauseAnalysis();
        doc.recommendedActions = analysis.recommendedActions();
        doc.mcpToolsUsed = analysis.mcpToolsUsed();
        doc.mcpContextAvailable = analysis.mcpContextAvailable();
        doc.modelUsed = analysis.modelUsed();
        doc.labels = new HashMap<>();
        doc.status = "PENDING";
        return doc;
    }
    public AiAnalysis toDomain() {
        return new AiAnalysis(podName, namespace, verdict, rootCauseAnalysis, recommendedActions,
                mcpToolsUsed != null ? mcpToolsUsed : List.of(), mcpContextAvailable);
    }

    public AiAnalysisView toView() {
        String model = (modelUsed != null && !modelUsed.isBlank()) ? modelUsed : "unknown";
        return new AiAnalysisView(podName, namespace, verdict, rootCauseAnalysis, recommendedActions, analyzedAt, model);
    }

    public String getId() { return id; }
    public String getPodName() { return podName; }
    public String getNamespace() { return namespace; }
    public String getVerdict() { return verdict; }
    public String getRootCauseAnalysis() { return rootCauseAnalysis; }
    public List<String> getRecommendedActions() { return recommendedActions; }
    public List<String> getMcpToolsUsed() { return mcpToolsUsed; }
    public boolean isMcpContextAvailable() { return mcpContextAvailable; }
    public Map<String, String> getLabels() { return labels; }
    public void setLabels(Map<String, String> labels) { this.labels = labels; }
    public Instant getAnalyzedAt() { return analyzedAt; }
    public Instant getSourceEventTimestamp() { return sourceEventTimestamp; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Instant getResolvedAt() { return resolvedAt; }
    public void setResolvedAt(Instant resolvedAt) { this.resolvedAt = resolvedAt; }
    public String getResolutionReason() { return resolutionReason; }
    public void setResolutionReason(String resolutionReason) { this.resolutionReason = resolutionReason; }
    public SeqNoPrimaryTerm getSeqNoPrimaryTerm() { return seqNoPrimaryTerm; }
    public String getModelUsed() { return modelUsed; }
    public void setModelUsed(String modelUsed) { this.modelUsed = modelUsed; }
}
