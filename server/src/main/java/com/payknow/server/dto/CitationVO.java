package com.payknow.server.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.List;

/**
 * 引用片段视图，字段名逐字对齐 web/app.js:307-313 citationOf（snake_case 输出）。
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class CitationVO {

    private String document;
    private String clause;
    private String headingPath;
    private String text;
    private String excerpt;
    private int excerptLength;
    private int fullLength;
    private boolean truncated;
    private double score;
    private List<String> matchReasons;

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

    public String getHeadingPath() {
        return headingPath;
    }

    public void setHeadingPath(String headingPath) {
        this.headingPath = headingPath;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public String getExcerpt() {
        return excerpt;
    }

    public void setExcerpt(String excerpt) {
        this.excerpt = excerpt;
    }

    public int getExcerptLength() {
        return excerptLength;
    }

    public void setExcerptLength(int excerptLength) {
        this.excerptLength = excerptLength;
    }

    public int getFullLength() {
        return fullLength;
    }

    public void setFullLength(int fullLength) {
        this.fullLength = fullLength;
    }

    public boolean isTruncated() {
        return truncated;
    }

    public void setTruncated(boolean truncated) {
        this.truncated = truncated;
    }

    public double getScore() {
        return score;
    }

    public void setScore(double score) {
        this.score = score;
    }

    public List<String> getMatchReasons() {
        return matchReasons;
    }

    public void setMatchReasons(List<String> matchReasons) {
        this.matchReasons = matchReasons;
    }
}
