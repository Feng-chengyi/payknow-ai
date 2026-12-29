package com.payknow.server.controller;

import com.payknow.server.dto.ApiError;
import com.payknow.server.dto.AskRequest;
import com.payknow.server.dto.AskResponse;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.AuditService;
import com.payknow.server.service.AskService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 问答判定接口：按 JWT 角色取对应不可变快照，READONLY 仅 PUBLIC 且不选择模型。
 */
@RestController
@RequestMapping("/api/ask")
public class AskController {

    private final AskService askService;
    private final AuditService auditService;

    public AskController(AskService askService, AuditService auditService) {
        this.askService = askService;
        this.auditService = auditService;
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR','READONLY')")
    public ApiError ask(@RequestBody AskRequest request) {
        UserPrincipal user = UserPrincipal.current();
        AskResponse response = askService.ask(request.getQuestion(), request.getScene(),
                request.getMode(), user);
        // 只记分流与模型诊断，不记问题正文或模型回答，避免敏感内容进入审计表
        auditService.record(user, request.getScene(),
                "ASK", "behavior=" + response.getBehavior()
                        + " route=" + response.getRoute()
                        + " model_status=" + response.getModelStatus(), "200");
        return ApiError.ok(response);
    }
}
