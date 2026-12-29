package com.payknow.server.service;

import com.payknow.server.entity.DocumentEntity;
import com.payknow.server.security.UserPrincipal;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 文档级可见性与写入权限守卫，只信任 JWT 解析出的 UserPrincipal。
 *
 * <p>可见性分三档：PUBLIC &lt; OPERATIONS &lt; ADMIN_ONLY；
 * 请求体中的 role/createdBy/visibility 越权字段一律以本类判定为准。
 */
@Component
public class DocumentAccessGuard {

    public static final String PUBLIC = "PUBLIC";
    public static final String OPERATIONS = "OPERATIONS";
    public static final String ADMIN_ONLY = "ADMIN_ONLY";

    /** 角色可见的 visibility 列表，直接用于 MyBatis visibilityFilter 谓词。 */
    public List<String> allowedVisibilities(UserPrincipal user) {
        if (user == null) {
            return List.of(PUBLIC);
        }
        return switch (user.getRole()) {
            case UserPrincipal.ROLE_ADMIN -> List.of(PUBLIC, OPERATIONS, ADMIN_ONLY);
            case UserPrincipal.ROLE_OPERATOR -> List.of(PUBLIC, OPERATIONS);
            default -> List.of(PUBLIC);
        };
    }

    /** 判断某档可见性是否对当前用户可见。 */
    public boolean isVisible(UserPrincipal user, String visibility) {
        return allowedVisibilities(user).contains(visibility);
    }

    /** 校验上传时的 visibility 是否在当前角色上限内。 */
    public void checkUploadVisibility(UserPrincipal user, String visibility) {
        if (user == null || user.isReadOnly()) {
            throw new AccessDeniedException("只读角色不能上传文档");
        }
        if (!List.of(PUBLIC, OPERATIONS, ADMIN_ONLY).contains(visibility)) {
            throw new IllegalArgumentException("visibility 仅支持 PUBLIC / OPERATIONS / ADMIN_ONLY");
        }
        if (!isVisible(user, visibility)) {
            throw new AccessDeniedException("当前角色无权上传 " + visibility + " 文档");
        }
    }

    /** 校验删除或覆盖同名文档：OPERATOR 不得删改 ADMIN_ONLY 文档。 */
    public void checkModifyDocument(UserPrincipal user, DocumentEntity existing) {
        if (user == null || user.isReadOnly()) {
            throw new AccessDeniedException("只读角色不能修改或删除文档");
        }
        if (existing != null && !isVisible(user, existing.getVisibility())) {
            throw new AccessDeniedException("无权修改或删除 " + existing.getVisibility() + " 文档");
        }
    }
}
