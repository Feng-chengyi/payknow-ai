package com.payknow.server.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GET /api/config/model 响应体：仅 ADMIN 可见，绝不返回 apiKey。
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ModelConfigVO {

    private boolean configured;
    private String baseUrlHost = "";
    private String model = "";
    private String routeMode = "auto";
    private Map<String, Double> thresholds = new LinkedHashMap<>();
    @JsonProperty("price_per_1k_tokens")
    private double pricePer1kTokens;

    public boolean isConfigured() {
        return configured;
    }

    public void setConfigured(boolean configured) {
        this.configured = configured;
    }

    public String getBaseUrlHost() {
        return baseUrlHost;
    }

    public void setBaseUrlHost(String baseUrlHost) {
        this.baseUrlHost = baseUrlHost == null ? "" : baseUrlHost;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model == null ? "" : model;
    }

    public String getRouteMode() {
        return routeMode;
    }

    public void setRouteMode(String routeMode) {
        this.routeMode = routeMode == null ? "auto" : routeMode;
    }

    public Map<String, Double> getThresholds() {
        return thresholds;
    }

    public void setThresholds(Map<String, Double> thresholds) {
        this.thresholds = thresholds == null ? new LinkedHashMap<>() : thresholds;
    }

    public double getPricePer1kTokens() {
        return pricePer1kTokens;
    }

    public void setPricePer1kTokens(double pricePer1kTokens) {
        this.pricePer1kTokens = pricePer1kTokens;
    }
}
