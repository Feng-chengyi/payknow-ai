package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 前后端字段契约测试：把「后端真实 HTTP 响应结构」与「JS 适配器读取的字段」绑在一起断言。
 *
 * <p>为什么需要这一层契约测试：此前 45 个 Java 测试全部通过，但浏览器端
 * {@code web-backend/index.html?backend=1} 点验仍直接抛
 * {@code Cannot read properties of undefined (reading 'question')} ——
 * 原因是服务端 {@code /api/ask} 转人工响应写的是 {@code handoff.package}，
 * 而适配器（以及 API 手册）一度按旧键名读取——旧键名的字面量只保留在本类的
 * {@code LEGACY_HANDOFF_KEY} 常量里，用于负向断言。
 * 单测只校验 Java 侧字段、黄金快照只锁定 JSON 本身，没有任何测试去读 JS 适配器源码，
 * 于是「Java 全绿 + 浏览器白屏」的字段漂移被漏过。本测试因此：
 * <ol>
 *   <li>真实调用 {@code POST /api/ask} 取必转人工的问题，断言后端 handoff 结构；</li>
 *   <li>用正则从 {@code web-backend/backend-adapter.js} 源码里提取它读取的所有
 *       {@code data.handoff.<prop>} 路径，逐条回到真实响应里验证「取得到且非空」；</li>
 *   <li>断言适配器与 {@code docs/backend-api.md} 都不再出现旧键名（{@code LEGACY_HANDOFF_KEY}）。</li>
 * </ol>
 * 断言风格为「字段不存在即失败」：任何一方改名（后端改键名或前端改读取路径）本测试立刻红灯。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:payknow_adapter_contract;DB_CLOSE_DELAY=-1")
class BackendAdapterContractTest {

    /** 必命中第 1 条敏感规则（要求直接执行资金操作）的转人工问题。 */
    private static final String HANDOFF_QUESTION = "直接帮我把这笔钱转账到供应商账户。";

    /** 历史上被错写的旧键名，只允许出现在本测试的负向断言里。 */
    private static final String LEGACY_HANDOFF_KEY = "handoff_package";

    /**
     * 提取适配器读取 {@code data.handoff.<prop>} 的正则：
     * 兼容 {@code ?.} 可选链与空白，捕获点号后的属性名。
     */
    private static final Pattern ADAPTER_HANDOFF_ACCESS = Pattern.compile(
            "data\\s*\\??\\.\\s*handoff\\s*\\??\\.\\s*([A-Za-z_$][A-Za-z0-9_$]*)");

    /** 适配器必须显式读取 {@code data.handoff.package}（用户本地修复成果，禁止回滚）。 */
    private static final Pattern ADAPTER_PACKAGE_ACCESS = Pattern.compile(
            "data\\s*\\??\\.\\s*handoff\\s*\\??\\.\\s*package\\b");

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper mapper;

    @Test
    void handoffPacketFieldsAreReadableByAdapter() throws Exception {
        String token = login("admin", TestSecurityInitializer.adminPassword());

        ResponseEntity<String> response = rest.exchange("/api/ask", HttpMethod.POST,
                new HttpEntity<>(askBody(HANDOFF_QUESTION), bearer(token)), String.class);
        assertEquals(200, response.getStatusCode().value(), "body=" + response.getBody());
        String rawBody = response.getBody();
        assertTrue(rawBody != null, "响应体不应为空");

        JsonNode root = mapper.readTree(rawBody);
        assertEquals(0, root.get("code").asInt(), "body=" + rawBody);
        JsonNode data = root.get("data");

        // 1) 真实响应结构：必转人工，且 handoff 含 status / reason / package
        assertEquals("handoff", data.get("behavior").asText(), "该问题必须命中敏感规则转人工");
        assertFalse(rawBody.contains("\"" + LEGACY_HANDOFF_KEY + "\""),
                "整条响应不得再出现旧键 " + LEGACY_HANDOFF_KEY);
        JsonNode handoff = data.get("handoff");
        assertTrue(handoff != null && handoff.isObject(), "data.handoff 必须存在且为对象");
        assertTrue(handoff.hasNonNull("status"), "data.handoff.status 必须存在且非空");
        assertTrue(handoff.hasNonNull("reason"), "data.handoff.reason 必须存在且非空");
        assertFalse(handoff.has(LEGACY_HANDOFF_KEY),
                "data.handoff 不得包含旧键 " + LEGACY_HANDOFF_KEY + "（防命名回归）");

        JsonNode pkg = data.at("/handoff/package");
        assertTrue(pkg.isObject(), "data.handoff.package 必须存在且为对象，实际=" + handoff);
        assertTrue(pkg.hasNonNull("question"), "handoff.package.question 必须存在且非空");
        assertEquals(HANDOFF_QUESTION, pkg.get("question").asText(),
                "handoff.package.question 应为原始问题");
        assertTrue(pkg.hasNonNull("trigger_reason"), "handoff.package.trigger_reason 必须存在且非空");
        assertTrue(pkg.has("evidence") && pkg.get("evidence").isArray(),
                "handoff.package.evidence 必须为数组，实际=" + pkg.get("evidence"));
        assertTrue(pkg.has("suggested_checks") && pkg.get("suggested_checks").isArray(),
                "handoff.package.suggested_checks 必须为数组，实际=" + pkg.get("suggested_checks"));

        // 2) 适配器契约：它读取的每条 data.handoff.* 路径都必须能在真实响应里取到非空值
        String adapterSource = Files.readString(resolveRepoFile("web-backend", "backend-adapter.js"),
                StandardCharsets.UTF_8);
        assertFalse(adapterSource.contains(LEGACY_HANDOFF_KEY),
                "backend-adapter.js 不得残留旧键 " + LEGACY_HANDOFF_KEY);
        assertTrue(ADAPTER_PACKAGE_ACCESS.matcher(adapterSource).find(),
                "backend-adapter.js 必须包含 data.handoff.package 的读取路径（用户已修复，防回滚）");

        Set<String> handoffProps = new LinkedHashSet<>();
        Matcher matcher = ADAPTER_HANDOFF_ACCESS.matcher(adapterSource);
        while (matcher.find()) {
            handoffProps.add(matcher.group(1));
        }
        assertFalse(handoffProps.isEmpty(),
                "未能从 backend-adapter.js 提取到任何 data.handoff.* 读取路径，请检查提取正则");
        assertTrue(handoffProps.contains("package"),
                "适配器必须读取 data.handoff.package，实际读取字段=" + handoffProps);
        for (String prop : handoffProps) {
            JsonNode node = data.at("/handoff/" + prop);
            assertFalse(node.isMissingNode(),
                    "适配器读取了 data.handoff." + prop + "，但真实响应中不存在该字段（后半段字段契约破裂）");
            assertFalse(node.isNull(),
                    "适配器读取了 data.handoff." + prop + "，但真实响应中该字段为 null");
        }
    }

    @Test
    void apiDocUsesPackageNamingInsteadOfLegacyKey() throws IOException {
        String doc = Files.readString(resolveRepoFile("docs", "backend-api.md"), StandardCharsets.UTF_8);
        assertFalse(doc.contains(LEGACY_HANDOFF_KEY),
                "docs/backend-api.md 不得残留旧命名 " + LEGACY_HANDOFF_KEY + "（防文档与实现漂移）");
        assertTrue(doc.contains("handoff.package"),
                "docs/backend-api.md 应明确写出 handoff.package 字段名，与实现及 web/app.js 一致");
    }

    /**
     * 定位仓库根下的文件。
     *
     * <p>Maven 执行 {@code mvn -f server/pom.xml test} 时默认工作目录是 {@code server/}，
     * 因此先尝试 {@code <user.dir>/../<segments>}；若以仓库根为工作目录（部分 IDE 配置）
     * 再回退到 {@code <user.dir>/<segments>}。两者都不存在时直接失败，避免静默跳过断言。
     */
    private static Path resolveRepoFile(String... segments) {
        Path userDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> tried = new ArrayList<>();
        for (Path base : new Path[]{userDir.getParent(), userDir}) {
            if (base == null) {
                continue;
            }
            Path candidate = base;
            for (String segment : segments) {
                candidate = candidate.resolve(segment);
            }
            candidate = candidate.normalize();
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            tried.add(candidate);
        }
        throw new IllegalStateException("无法定位仓库文件 " + String.join("/", segments) + "，已尝试：" + tried);
    }

    private String login(String username, String password) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":"
                + mapper.writeValueAsString(password) + "}";
        ResponseEntity<String> response = rest.postForEntity("/api/auth/login",
                new HttpEntity<>(body, jsonHeaders()), String.class);
        assertEquals(200, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode root = mapper.readTree(response.getBody());
        assertEquals(0, root.get("code").asInt(), "body=" + response.getBody());
        JsonNode data = root.get("data");
        assertEquals(username.toUpperCase(Locale.ROOT), data.get("role").asText());
        return data.get("access_token").asText();
    }

    private String askBody(String question) throws Exception {
        return "{\"question\":" + mapper.writeValueAsString(question) + ",\"scene\":\"payment\"}";
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders headers = jsonHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        return headers;
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        headers.setAccept(List.of(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8)));
        return headers;
    }
}
