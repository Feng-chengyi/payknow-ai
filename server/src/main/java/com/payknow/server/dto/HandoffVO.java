package com.payknow.server.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.List;

/**
 * 转人工包裹，逐字对齐 web/app.js:315-321 handoff。
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class HandoffVO {

    private String status;
    private String reason;
    private HandoffPackage handoffPackage;

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    /** 用 @JsonProperty 固定 JSON 键名 package（Java 关键字不能作字段名）。 */
    @com.fasterxml.jackson.annotation.JsonProperty("package")
    public HandoffPackage getHandoffPackage() {
        return handoffPackage;
    }

    public void setHandoffPackage(HandoffPackage handoffPackage) {
        this.handoffPackage = handoffPackage;
    }

    /** handoff.package 内容。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class HandoffPackage {
        private String question;
        private String triggerReason;
        private List<EvidenceRef> evidence;
        private List<String> suggestedChecks;

        public String getQuestion() {
            return question;
        }

        public void setQuestion(String question) {
            this.question = question;
        }

        public String getTriggerReason() {
            return triggerReason;
        }

        public void setTriggerReason(String triggerReason) {
            this.triggerReason = triggerReason;
        }

        public List<EvidenceRef> getEvidence() {
            return evidence;
        }

        public void setEvidence(List<EvidenceRef> evidence) {
            this.evidence = evidence;
        }

        public List<String> getSuggestedChecks() {
            return suggestedChecks;
        }

        public void setSuggestedChecks(List<String> suggestedChecks) {
            this.suggestedChecks = suggestedChecks;
        }
    }

    /** 转人工证据引用（只含 document 与 clause）。 */
    public static class EvidenceRef {
        private String document;
        private String clause;

        public String getDocument() {
            return document;
        }

        public void setDocument(String document) {
            this.document = document;
        }

        public String getClause() {
            return clause;
        }

        public void setClause(String clause) {
            this.clause = clause;
        }
    }
}
