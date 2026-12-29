package com.payknow.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * 模型代理配置：全部来自环境变量，无默认 API Key、无默认 Base URL。
 *
 * <p>baseUrl / apiKey / modelName 三者齐备才算 configured；任一缺失即保持
 * route=local, model_status=DISABLED 的既定降级行为。apiKey 仅用于出站请求头，
 * 绝不写入日志、异常信息或 /api/config/model 响应。
 */
@Component
@ConfigurationProperties(prefix = "payknow.model")
public class ModelProxyProperties {

    private String baseUrl = "";
    private String apiKey = "";
    private String modelName = "";
    private long timeoutMs = 15000;
    private String routeMode = "auto";
    private double pricePer1kTokens = 0.01;

    /** 三项模型连接参数齐备才算已配置。 */
    public boolean isConfigured() {
        return present(baseUrl) && present(apiKey) && present(modelName);
    }

    /** 启动期校验路由模式、超时与估算单价，非法值立即启动失败。 */
    public void validate() {
        if (!"auto".equals(routeMode) && !"local".equals(routeMode) && !"model".equals(routeMode)) {
            throw new IllegalStateException(
                    "安全配置非法：PAYKNOW_MODEL_ROUTE_MODE 仅支持 auto / local / model");
        }
        if (timeoutMs <= 0) {
            throw new IllegalStateException("安全配置非法：PAYKNOW_MODEL_TIMEOUT_MS 必须大于 0");
        }
        if (pricePer1kTokens < 0) {
            throw new IllegalStateException("安全配置非法：PAYKNOW_PRICE_PER_1K_TOKENS 不能为负数");
        }
        if (present(baseUrl)) {
            try {
                URI uri = new URI(baseUrl);
                if (uri.getScheme() == null || uri.getHost() == null) {
                    throw new IllegalStateException("安全配置非法：PAYKNOW_MODEL_BASE_URL 必须是含主机名的绝对 URL");
                }
            } catch (URISyntaxException e) {
                throw new IllegalStateException("安全配置非法：PAYKNOW_MODEL_BASE_URL 格式错误", e);
            }
        }
    }

    /** 仅暴露 Base URL 主机名，避免外泄路径或查询参数中的敏感信息。 */
    public String baseUrlHost() {
        if (!present(baseUrl)) {
            return "";
        }
        try {
            String host = new URI(baseUrl).getHost();
            return host == null ? "" : host;
        } catch (URISyntaxException e) {
            return "";
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    public String getBaseUrl() {
        return baseUrl == null ? "" : baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
    }

    public String getApiKey() {
        return apiKey == null ? "" : apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
    }

    public String getModelName() {
        return modelName == null ? "" : modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName == null ? "" : modelName.trim();
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public String getRouteMode() {
        return routeMode == null ? "auto" : routeMode;
    }

    public void setRouteMode(String routeMode) {
        this.routeMode = routeMode == null ? "auto" : routeMode.trim();
    }

    public double getPricePer1kTokens() {
        return pricePer1kTokens;
    }

    public void setPricePer1kTokens(double pricePer1kTokens) {
        this.pricePer1kTokens = pricePer1kTokens;
    }
}
