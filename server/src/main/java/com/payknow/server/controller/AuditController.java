package com.payknow.server.controller;

import com.payknow.server.dto.ApiError;
import com.payknow.server.dto.AuditLogVO;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.AuditService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计日志查询接口：仅 ADMIN（全量）与 OPERATOR（仅自己）可用。
 *
 * <p>READONLY 由 @PreAuthorize 拒绝并由 RestAccessDeniedHandler 统一返回 40301，
 * 同时写一条 ACCESS_DENIED；行级范围由 AuditService 按 JWT sub 强制，不信任 query 参数。
 */
@RestController
@RequestMapping("/api/audit-logs")
public class AuditController {

    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    public ApiError list(@RequestParam(required = false) String from,
                         @RequestParam(required = false) String to,
                         @RequestParam(required = false) String action,
                         @RequestParam(required = false) String actor,
                         @RequestParam(defaultValue = "1") int page,
                         @RequestParam(defaultValue = "20") int size) {
        AuditLogVO.Page result = auditService.query(from, to, action, actor, page, size,
                UserPrincipal.current());
        return ApiError.ok(result);
    }
}
