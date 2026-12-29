package com.payknow.server.controller;

import com.payknow.server.config.ModelProxyProperties;
import com.payknow.server.dto.ApiError;
import com.payknow.server.dto.ModelConfigVO;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型配置只读接口：仅 ADMIN 可用，只暴露脱敏信息，严禁回显 API Key。
 */
@RestController
@RequestMapping("/api/config/model")
public class ConfigController {

    private final ModelProxyProperties properties;

    public ConfigController(ModelProxyProperties properties) {
        this.properties = properties;
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ApiError modelConfig() {
        ModelConfigVO vo = new ModelConfigVO();
        vo.setConfigured(properties.isConfigured());
        vo.setBaseUrlHost(properties.baseUrlHost());
        vo.setModel(properties.getModelName());
        vo.setRouteMode(properties.getRouteMode());
        Map<String, Double> thresholds = new LinkedHashMap<>();
        thresholds.put("low", 0.10);
        thresholds.put("high", 0.35);
        vo.setThresholds(thresholds);
        vo.setPricePer1kTokens(properties.getPricePer1kTokens());
        return ApiError.ok(vo);
    }
}
