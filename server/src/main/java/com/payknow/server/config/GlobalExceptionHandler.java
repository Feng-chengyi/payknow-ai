package com.payknow.server.config;

import com.payknow.server.dto.ApiError;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 全局异常处理：统一返回 {"code":非0,"data":null,"message":"..."} 外壳，
 * 不向前端暴露内部异常堆栈。
 *
 * <p>40101 = 账号密码错；40102 = Token 缺失/无效/过期（由 Security 入口点输出）；
 * 40301 = 无权限。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final AuditService auditService;

    public GlobalExceptionHandler(AuditService auditService) {
        this.auditService = auditService;
    }

    /** 登录账号或密码错误。 */
    @ExceptionHandler(BadCredentialsException.class)
    public ResponseEntity<ApiError> handleBadCredentials(BadCredentialsException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiError.fail(40101, e.getMessage() == null ? "账号或密码错误" : e.getMessage()));
    }

    /** 角色权限不足或访问超出可见范围的文档；@PreAuthorize 拒绝也在此补写 ACCESS_DENIED 审计。 */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiError> handleAccessDenied(AccessDeniedException e) {
        UserPrincipal user = UserPrincipal.current();
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        HttpServletRequest request = attributes instanceof ServletRequestAttributes servletAttributes
                ? servletAttributes.getRequest() : null;
        String uri = request == null ? "" : request.getMethod() + " " + request.getRequestURI();
        auditService.record(request, user, "SYSTEM", "ACCESS_DENIED",
                "越权访问：" + uri + " " + e.getMessage(), "403");
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiError.fail(40301, e.getMessage() == null ? "无权限执行该操作" : e.getMessage()));
    }

    /** 参数校验、空问题、非法文件名等业务输入错误。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiError.fail(400, e.getMessage() == null ? "请求参数非法" : e.getMessage()));
    }

    /** 未预期异常兜底。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleException(Exception e) {
        LOG.error("请求处理失败", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiError.fail(500, "服务器内部错误"));
    }
}
