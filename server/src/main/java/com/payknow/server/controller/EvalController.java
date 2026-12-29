package com.payknow.server.controller;

import com.payknow.server.dto.ApiError;
import com.payknow.server.service.EvalService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 评测运行接口：仅 ADMIN / OPERATOR 可用，READONLY 40301；评测使用 classpath 隔离快照。
 */
@RestController
@RequestMapping("/api/eval/run")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    /** 默认 scene=payment（45 条），支持 service（5 条）与 compliance（4 条）。 */
    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    public ApiError run(@RequestBody(required = false) Map<String, String> body) {
        String scene = body == null ? null : body.get("scene");
        return ApiError.ok(evalService.runEval(scene));
    }
}
