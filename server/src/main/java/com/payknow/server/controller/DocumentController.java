package com.payknow.server.controller;

import com.payknow.server.dto.ApiError;
import com.payknow.server.dto.DocumentVO;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.AuditService;
import com.payknow.server.service.DocumentService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 文档管理接口：方法级 @PreAuthorize 强制角色，行级可见性与 createdBy 由服务端 JWT 决定。
 */
@RestController
@RequestMapping("/api/documents")
public class DocumentController {

    private final DocumentService documentService;
    private final AuditService auditService;

    public DocumentController(DocumentService documentService, AuditService auditService) {
        this.documentService = documentService;
        this.auditService = auditService;
    }

    /** 列出当前角色可见文档及版本、片段数。 */
    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR','READONLY')")
    public ApiError list() {
        return ApiError.ok(documentService.listDocuments(UserPrincipal.current()));
    }

    /** 上传或覆盖同名文档；visibility 受角色上限约束，createdBy 只取 JWT sub。 */
    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    public ApiError add(@RequestBody Map<String, Object> body) {
        String name = body.get("name") == null ? "" : String.valueOf(body.get("name"));
        String content = body.get("content") == null ? "" : String.valueOf(body.get("content"));
        String visibility = body.get("visibility") == null ? null : String.valueOf(body.get("visibility"));
        UserPrincipal user = UserPrincipal.current();
        DocumentVO vo = documentService.addDocument(name, content, "UPLOADED",
                visibility, user == null ? null : user.getUsername(), user);
        auditService.record(user, "SYSTEM", "UPLOAD_DOCUMENT",
                "上传/覆盖文档 " + vo.getName() + " v" + vo.getVersion()
                        + " visibility=" + vo.getVisibility(), "200");
        return ApiError.ok(vo);
    }

    /** 查看指定文档的条款切分结果；越权返回 40301。 */
    @GetMapping("/{id}/chunks")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR','READONLY')")
    public ApiError chunks(@PathVariable("id") Long id) {
        return ApiError.ok(documentService.getChunks(id, UserPrincipal.current()));
    }

    /** 删除文档并级联删除其片段；OPERATOR 禁删 ADMIN_ONLY 文档。 */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    public ApiError delete(@PathVariable("id") Long id) {
        UserPrincipal user = UserPrincipal.current();
        DocumentVO vo = documentService.deleteDocument(id, user);
        auditService.record(user, "SYSTEM", "DELETE_DOCUMENT",
                "删除文档 " + vo.getName() + " id=" + id, "200");
        return ApiError.ok(vo);
    }

    /** 载入示例文档包，mode=merge/replace，scene=payment/service/compliance。 */
    @PostMapping("/samples")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    public ApiError loadSamples(@RequestBody(required = false) Map<String, String> body) {
        Map<String, String> params = body == null ? Map.of() : body;
        UserPrincipal user = UserPrincipal.current();
        String mode = params.get("mode") == null ? "merge" : params.get("mode");
        String scene = params.get("scene") == null ? "payment" : params.get("scene");
        List<DocumentVO> docs = documentService.loadSamples(mode, scene, user);
        auditService.record(user, scene, "LOAD_SAMPLES",
                "载入示例包 mode=" + mode + " scene=" + scene + " 共 " + docs.size() + " 篇", "200");
        return ApiError.ok(docs);
    }
}
