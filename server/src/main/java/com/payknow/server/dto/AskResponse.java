package com.payknow.server.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.List;

/**
 * POST /api/ask 应答，逐字对齐 web/app.js:315-363 askLocal / handoff 返回结构。
 *
 * <p>全局 Jackson 配置为 NON_NULL，因此 handoff / clarify 自动省略 tier 字段；
 * answer 单独标 ALWAYS，保证 handoff 时仍输出 "answer": null 与 JS 一致。
 * P3 中 answer 为最终展示答案（模型成功时为模型文本），local_answer 始终保留本地摘录。
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class AskResponse {

    private String behavior;
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private String answer;
    private List<CitationVO> citations;
    private double confidence;
    private String tier;
    /** JS 应答/澄清结果显式输出 "handoff": null，需绕过全局 NON_NULL。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private HandoffVO handoff;

    /** P3 模型路由诊断字段；仅在 /api/ask 路径赋值，评测路径保持 null 以维持黄金输出不变。 */
    private String route;
    private String modelStatus;
    private String fallbackReason;
    /** 始终为本地摘录答案，不受模型生成影响，便于黄金比对与排障。 */
    private String localAnswer;

    public String getLocalAnswer() {
        return localAnswer;
    }

    public void setLocalAnswer(String localAnswer) {
        this.localAnswer = localAnswer;
    }

    public String getRoute() {
        return route;
    }

    public void setRoute(String route) {
        this.route = route;
    }

    public String getModelStatus() {
        return modelStatus;
    }

    public void setModelStatus(String modelStatus) {
        this.modelStatus = modelStatus;
    }

    public String getFallbackReason() {
        return fallbackReason;
    }

    public void setFallbackReason(String fallbackReason) {
        this.fallbackReason = fallbackReason;
    }

    public String getBehavior() {
        return behavior;
    }

    public void setBehavior(String behavior) {
        this.behavior = behavior;
    }

    public String getAnswer() {
        return answer;
    }

    public void setAnswer(String answer) {
        this.answer = answer;
    }

    public List<CitationVO> getCitations() {
        return citations;
    }

    public void setCitations(List<CitationVO> citations) {
        this.citations = citations;
    }

    public double getConfidence() {
        return confidence;
    }

    public void setConfidence(double confidence) {
        this.confidence = confidence;
    }

    public String getTier() {
        return tier;
    }

    public void setTier(String tier) {
        this.tier = tier;
    }

    public HandoffVO getHandoff() {
        return handoff;
    }

    public void setHandoff(HandoffVO handoff) {
        this.handoff = handoff;
    }
}
