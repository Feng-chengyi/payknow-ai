package com.payknow.server.service;

import com.payknow.server.dto.AuditLogVO;
import com.payknow.server.entity.AuditLogEntity;
import com.payknow.server.mapper.AuditLogMapper;
import com.payknow.server.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 审计日志写入与查询服务：append-only、脱敏截断、按角色强制行级范围。
 *
 * <p>安全设计：审计写入失败绝不阻断业务主流程；detail 做换行剥离、敏感键值脱敏与
 * 1024 字符截断，绝不记录密码、JWT 或模型 API Key。查询时 ADMIN 全量、OPERATOR
 * 强制 actor = JWT sub（忽略请求中的 actor 越权参数），查询成功后自身追加一条 QUERY_AUDIT。
 * 评测 /api/eval/run 绝不经过本服务，保证评测与审计表零交集。
 */
@Service
public class AuditService {

    private static final Logger LOG = LoggerFactory.getLogger(AuditService.class);
    private static final int MAX_DETAIL_LENGTH = 1024;
    private static final int MAX_PAGE = 10000;
    private static final int MAX_SIZE = 100;
    private static final int MAX_OFFSET = 1_000_000;

    /** 匹配 apiKey / secret / password / token / Bearer 后的值，统一替换为 ***。 */
    private static final Pattern SENSITIVE_KV = Pattern.compile(
            "(?i)(api[_-]?key|secret|password|passwd|token|authorization|bearer)\\s*[:=]\\s*[\"']?([^\\s,;}\"']+)");

    /** 匹配 sk- 开头的密钥与 JWT 三段串，防止自由文本 detail 泄漏凭据。 */
    private static final Pattern SECRET_LIKE = Pattern.compile(
            "(?i)\\b(sk-[A-Za-z0-9_-]{6,}|eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})\\b");

    private static final Pattern ACTION_FORMAT = Pattern.compile("^[A-Z][A-Z0-9_]{2,47}$");

    private final AuditLogMapper auditLogMapper;

    public AuditService(AuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    /** 无显式 request 的埋点入口：自动从 RequestContextHolder 取当前请求 IP。 */
    public void record(UserPrincipal user, String scene, String action, String detail, String result) {
        record(resolveRequest(), user, scene, action, detail, result);
    }

    /** 追加一条审计日志；任何异常只记录告警，不改变业务响应。 */
    public void record(HttpServletRequest request,
                       UserPrincipal user,
                       String scene,
                       String action,
                       String detail,
                       String result) {
        try {
            AuditLogEntity entity = new AuditLogEntity();
            entity.setEventTime(LocalDateTime.now());
            entity.setActor(user == null ? "anonymous" : user.getUsername());
            entity.setRole(user == null ? "NONE" : user.getRole());
            entity.setScene(cleanField(scene, "SYSTEM", 32));
            entity.setAction(cleanAction(action));
            entity.setDetail(redact(detail));
            HttpServletRequest effective = request == null ? resolveRequest() : request;
            entity.setIp(effective == null ? "" : cleanField(effective.getRemoteAddr(), "", 64));
            entity.setResult(cleanField(result, "200", 16));
            auditLogMapper.insert(entity);
        } catch (Exception e) {
            LOG.warn("写入审计日志失败，action={}", action, e);
        }
    }

    /**
     * 分页查询审计日志，并在查询成功后写入一条 QUERY_AUDIT。
     *
     * @param from  起始时间，yyyy-MM-dd 或 ISO-8601，可空
     * @param to    结束时间，yyyy-MM-dd 或 ISO-8601，可空
     * @param action 操作类型精确匹配，可空
     * @param actor  操作者精确匹配，仅 ADMIN 生效；OPERATOR 强制为自己的 JWT sub
     * @param page   页码，默认 1，上限 10000
     * @param size   每页条数，默认 20，上限 100
     * @param user   JWT 身份，决定可见范围
     * @return 分页视图
     */
    public AuditLogVO.Page query(String from, String to, String action, String actor,
                                 int page, int size, UserPrincipal user) {
        if (user == null || (!isAdmin(user) && !isOperator(user))) {
            throw new AccessDeniedException("无权查询审计日志");
        }
        int safePage = Math.max(1, Math.min(page, MAX_PAGE));
        int safeSize = Math.max(1, Math.min(size, MAX_SIZE));
        String scopedActor = isAdmin(user) ? trimToNull(actor) : user.getUsername();
        String normalizedAction = trimToNull(action);
        LocalDateTime fromTime = parseStart(from);
        LocalDateTime toTime = parseEnd(to);
        int total = auditLogMapper.countByFilter(scopedActor, fromTime, toTime, normalizedAction);
        int offset = (int) Math.min((long) (safePage - 1) * safeSize, MAX_OFFSET);

        List<AuditLogVO> items = new ArrayList<>();
        for (AuditLogEntity entity : auditLogMapper.findByFilter(
                scopedActor, fromTime, toTime, normalizedAction, safeSize, offset)) {
            items.add(AuditLogVO.fromEntity(entity));
        }

        // 先查询再记录自身，保证本次分页结果与 total 稳定、可复现
        record(user, "SYSTEM", "QUERY_AUDIT",
                "查询审计日志 page=" + safePage + " size=" + safeSize
                        + (normalizedAction == null ? "" : " action=" + normalizedAction)
                        + (scopedActor == null ? "" : " actor=" + scopedActor),
                "200");

        AuditLogVO.Page result = new AuditLogVO.Page();
        result.setItems(items);
        result.setTotal(total);
        result.setPage(safePage);
        result.setSize(safeSize);
        return result;
    }

    /** 脱敏 + 换行剥离 + 长度截断，保证 detail 不出现凭据或日志注入内容。 */
    public static String redact(String detail) {
        if (detail == null) {
            return "";
        }
        String text = SENSITIVE_KV.matcher(detail).replaceAll("$1=***");
        text = SECRET_LIKE.matcher(text).replaceAll("***");
        text = text.replaceAll("[\\r\\n\\t]+", " ");
        return text.length() <= MAX_DETAIL_LENGTH ? text : text.substring(0, MAX_DETAIL_LENGTH);
    }

    private static HttpServletRequest resolveRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletAttributes) {
            return servletAttributes.getRequest();
        }
        return null;
    }

    private static boolean isAdmin(UserPrincipal user) {
        return "ADMIN".equals(user.getRole());
    }

    private static boolean isOperator(UserPrincipal user) {
        return "OPERATOR".equals(user.getRole());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String cleanField(String value, String fallback, int maxLength) {
        String text = value == null ? fallback : value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    private static String cleanAction(String action) {
        String text = cleanField(action, "UNKNOWN", 48);
        return ACTION_FORMAT.matcher(text).matches() ? text : "UNKNOWN";
    }

    private static LocalDateTime parseStart(String value) {
        String text = trimToNull(value);
        if (text == null) {
            return null;
        }
        try {
            if (text.length() == 10) {
                return LocalDate.parse(text).atStartOfDay();
            }
            return LocalDateTime.parse(text);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("from 时间格式应为 yyyy-MM-dd 或 ISO-8601："
                    + text.substring(0, Math.min(text.length(), 64)));
        }
    }

    private static LocalDateTime parseEnd(String value) {
        String text = trimToNull(value);
        if (text == null) {
            return null;
        }
        try {
            if (text.length() == 10) {
                return LocalDate.parse(text).atTime(LocalTime.MAX);
            }
            return LocalDateTime.parse(text);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("to 时间格式应为 yyyy-MM-dd 或 ISO-8601："
                    + text.substring(0, Math.min(text.length(), 64)));
        }
    }
}
