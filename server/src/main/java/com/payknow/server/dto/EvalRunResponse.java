package com.payknow.server.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * POST /api/eval/run 应答，逐行对齐 web/app.js:365-408 runEval / runEvalOnSamples。
 *
 * <p>嵌套类承载 summary / rows / bad_cases，避免为中间结构额外拆文件。
 * citation_hit 用 Boolean 包装类型以严格区分 null（无期望引用）与 false（未命中）。
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class EvalRunResponse {

    private Summary summary;
    private List<EvalRow> rows;
    private List<BadCase> badCases;

    public Summary getSummary() {
        return summary;
    }

    public void setSummary(Summary summary) {
        this.summary = summary;
    }

    public List<EvalRow> getRows() {
        return rows;
    }

    public void setRows(List<EvalRow> rows) {
        this.rows = rows;
    }

    public List<BadCase> getBadCases() {
        return badCases;
    }

    public void setBadCases(List<BadCase> badCases) {
        this.badCases = badCases;
    }

    /** 评测汇总指标，类别顺序按 JS 首次出现顺序保留。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Summary {
        private Map<String, CategorySummary> byCategory = new LinkedHashMap<>();
        private int total;
        private int passed;
        private Double passRate;
        private Double answerPassRate;
        private Double handoffRecall;
        private Double citationHitRate;
        private Double falseHandoffRate;
        private String note;

        public Map<String, CategorySummary> getByCategory() {
            return byCategory;
        }

        public void setByCategory(Map<String, CategorySummary> byCategory) {
            this.byCategory = byCategory;
        }

        public int getTotal() {
            return total;
        }

        public void setTotal(int total) {
            this.total = total;
        }

        public int getPassed() {
            return passed;
        }

        public void setPassed(int passed) {
            this.passed = passed;
        }

        public Double getPassRate() {
            return passRate;
        }

        public void setPassRate(Double passRate) {
            this.passRate = passRate;
        }

        public Double getAnswerPassRate() {
            return answerPassRate;
        }

        public void setAnswerPassRate(Double answerPassRate) {
            this.answerPassRate = answerPassRate;
        }

        public Double getHandoffRecall() {
            return handoffRecall;
        }

        public void setHandoffRecall(Double handoffRecall) {
            this.handoffRecall = handoffRecall;
        }

        public Double getCitationHitRate() {
            return citationHitRate;
        }

        public void setCitationHitRate(Double citationHitRate) {
            this.citationHitRate = citationHitRate;
        }

        public Double getFalseHandoffRate() {
            return falseHandoffRate;
        }

        public void setFalseHandoffRate(Double falseHandoffRate) {
            this.falseHandoffRate = falseHandoffRate;
        }

        public String getNote() {
            return note;
        }

        public void setNote(String note) {
            this.note = note;
        }
    }

    /** 单类别指标。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class CategorySummary {
        private int total;
        private int passed;
        private Double passRate;

        public int getTotal() {
            return total;
        }

        public void setTotal(int total) {
            this.total = total;
        }

        public int getPassed() {
            return passed;
        }

        public void setPassed(int passed) {
            this.passed = passed;
        }

        public Double getPassRate() {
            return passRate;
        }

        public void setPassRate(Double passRate) {
            this.passRate = passRate;
        }
    }

    /** 单条评测明细行。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class EvalRow {
        private String id;
        private String category;
        private String question;
        private String expectedBehavior;
        private String actualBehavior;
        private List<String> expectedCitations;
        private List<String> actualCitations;
        /** 无期望引用时必须输出 "citation_hit": null，不能省略也不能变成 false。 */
        @JsonInclude(JsonInclude.Include.ALWAYS)
        private Boolean citationHit;
        private boolean passed;
        private double confidence;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getCategory() {
            return category;
        }

        public void setCategory(String category) {
            this.category = category;
        }

        public String getQuestion() {
            return question;
        }

        public void setQuestion(String question) {
            this.question = question;
        }

        public String getExpectedBehavior() {
            return expectedBehavior;
        }

        public void setExpectedBehavior(String expectedBehavior) {
            this.expectedBehavior = expectedBehavior;
        }

        public String getActualBehavior() {
            return actualBehavior;
        }

        public void setActualBehavior(String actualBehavior) {
            this.actualBehavior = actualBehavior;
        }

        public List<String> getExpectedCitations() {
            return expectedCitations;
        }

        public void setExpectedCitations(List<String> expectedCitations) {
            this.expectedCitations = expectedCitations;
        }

        public List<String> getActualCitations() {
            return actualCitations;
        }

        public void setActualCitations(List<String> actualCitations) {
            this.actualCitations = actualCitations;
        }

        public Boolean getCitationHit() {
            return citationHit;
        }

        public void setCitationHit(Boolean citationHit) {
            this.citationHit = citationHit;
        }

        public boolean isPassed() {
            return passed;
        }

        public void setPassed(boolean passed) {
            this.passed = passed;
        }

        public double getConfidence() {
            return confidence;
        }

        public void setConfidence(double confidence) {
            this.confidence = confidence;
        }
    }

    /** 未通过用例及其失败归因。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class BadCase {
        private String id;
        private String category;
        private String question;
        private String expectedBehavior;
        private String actualBehavior;
        private List<String> expectedCitations;
        private List<String> actualCitations;
        /** 无期望引用时必须输出 "citation_hit": null，不能省略也不能变成 false。 */
        @JsonInclude(JsonInclude.Include.ALWAYS)
        private Boolean citationHit;
        private boolean passed;
        private double confidence;
        private String badCaseType;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getCategory() {
            return category;
        }

        public void setCategory(String category) {
            this.category = category;
        }

        public String getQuestion() {
            return question;
        }

        public void setQuestion(String question) {
            this.question = question;
        }

        public String getExpectedBehavior() {
            return expectedBehavior;
        }

        public void setExpectedBehavior(String expectedBehavior) {
            this.expectedBehavior = expectedBehavior;
        }

        public String getActualBehavior() {
            return actualBehavior;
        }

        public void setActualBehavior(String actualBehavior) {
            this.actualBehavior = actualBehavior;
        }

        public List<String> getExpectedCitations() {
            return expectedCitations;
        }

        public void setExpectedCitations(List<String> expectedCitations) {
            this.expectedCitations = expectedCitations;
        }

        public List<String> getActualCitations() {
            return actualCitations;
        }

        public void setActualCitations(List<String> actualCitations) {
            this.actualCitations = actualCitations;
        }

        public Boolean getCitationHit() {
            return citationHit;
        }

        public void setCitationHit(Boolean citationHit) {
            this.citationHit = citationHit;
        }

        public boolean isPassed() {
            return passed;
        }

        public void setPassed(boolean passed) {
            this.passed = passed;
        }

        public double getConfidence() {
            return confidence;
        }

        public void setConfidence(double confidence) {
            this.confidence = confidence;
        }

        public String getBadCaseType() {
            return badCaseType;
        }

        public void setBadCaseType(String badCaseType) {
            this.badCaseType = badCaseType;
        }
    }
}
