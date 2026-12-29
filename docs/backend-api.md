# PayKnow AI 后端 API 手册（P0–P4）

本文面向学习 Java 后端的开发者，完整列出 Spring Boot 服务端（P0–P4）的 HTTP 接口、契约、错误码、环境变量与可复现的 curl 验收命令。

> 对应实现：`server/`；静态演示入口：`web/index.html`（零字节改动）；可选后端增强入口：`web-backend/index.html?backend=1`。

---

## 1. 统一响应外壳与错误码

所有业务接口返回统一 JSON：

```json
{"code": 0, "data": {...}, "message": "ok"}
```

全局 Jackson 配置为 `non_null`，但 `ApiError.data`、`AskResponse.answer`、`AskResponse.handoff` 显式 `@JsonInclude(ALWAYS)`，保证错误响应和 `handoff` 分支仍输出 `data: null` / `answer: null` / `handoff: null`，与 `web/app.js` 的 JS 基线逐字对齐。

| HTTP 状态 | `code` | 含义 | 是否写审计 |
|---|---|---|---|
| 200 | `0` | 成功 | 视操作而定 |
| 400 | `400` | 参数非法（空问题、非法文件名、错误的时间过滤格式等） | 否 |
| 401 | `40101` | 账号或密码错误 | `LOGIN_FAILED` |
| 401 | `40102` | Token 缺失 / 无效 / 过期 | `ACCESS_DENIED` |
| 403 | `40301` | 角色无权限或访问超出可见范围 | `ACCESS_DENIED` |
| 500 | `500` | 服务器内部错误（不暴露堆栈） | 否 |

---

## 2. 鉴权与身份

### `POST /api/auth/login`（匿名可达）

请求体：

```json
{"username": "admin", "password": "<由环境变量注入的演示密码>"}
```

响应 `data`：

```json
{
  "access_token": "<HS256 JWT>",
  "token_type": "Bearer",
  "expires_in": 7200,
  "username": "admin",
  "role": "ADMIN"
}
```

JWT 载荷为 `sub / role / iat / exp / jti`，后续请求统一带 `Authorization: Bearer <access_token>`。请求体中的 `role` 字段永远不会生效。

### `GET /api/auth/me`（需登录）

```json
{"data": {"username": "admin", "role": "ADMIN", "visible_scopes": ["PUBLIC", "OPERATIONS", "ADMIN_ONLY"]}}
```

### `GET /api/health`（匿名可达）

```json
{"status": "UP"}
```

### `GET /h2-console/**`（匿名可达，仅 dev profile）

H2 内存库控制台；安全链配置 `frameOptions(SAMEORIGIN)` 以保证 iframe 可用。mysql profile 下关闭。

---

## 3. 权限矩阵（服务端强制，不信任请求体）

| 能力 | ADMIN | OPERATOR | READONLY |
|---|---|---|---|
| 可见文档 | 全部 | PUBLIC + OPERATIONS | 仅 PUBLIC |
| `POST /api/ask` | 全量快照，可选模型 | 可见快照，可选模型 | 仅 PUBLIC 快照，强制 `route=local` |
| `GET /api/documents`、`GET /api/documents/{id}/chunks` | 全部 | 可见范围 | 可见范围 |
| `POST /api/documents`、`DELETE /api/documents/{id}`、`POST /api/documents/samples` | 全部 | 可见范围；禁删/覆盖 ADMIN_ONLY | 40301 |
| `POST /api/eval/run` | 允许 | 允许 | 40301 |
| `GET /api/audit-logs` | 全量 | 仅 `actor = JWT sub` | 40301 |
| `GET /api/config/model` | 允许 | 40301 | 40301 |

三层强制顺序：`SecurityConfig` 无状态 JWT 链 → `@PreAuthorize` 方法级角色 → `DocumentAccessGuard` / MyBatis `visibilityFilter` / `AuditService` 行级范围。

---

## 4. 接口清单

### 4.1 文档管理

| 方法与路径 | 权限 | 说明 |
|---|---|---|
| `GET /api/documents` | ADMIN / OPERATOR / READONLY | 列出当前角色可见文档，含 `id/name/version/source_type/scene/visibility/doc_version/effective_label/scope/expiry_date/status/created_by/updated_at/chunk_count` |
| `POST /api/documents` | ADMIN / OPERATOR | 上传或覆盖同名 `.md`/`.txt`；`created_by` 只取 JWT `sub`；`visibility` 受角色上限约束 |
| `GET /api/documents/{id}/chunks` | ADMIN / OPERATOR / READONLY | 返回 `sequence/document/heading_path/clause/text`；越权返回 40301 |
| `DELETE /api/documents/{id}` | ADMIN / OPERATOR | 删除文档并级联删除 chunks；刷新三档不可变快照 |
| `POST /api/documents/samples` | ADMIN / OPERATOR | `{"mode":"merge\|replace","scene":"payment\|service\|compliance"}` |

上传示例（用 `--data-binary @-` 避免 Windows 中文编码问题）：

```bash
cat <<'EOF' | curl --noproxy '*' -sS -X POST http://127.0.0.1:8080/api/documents \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json; charset=UTF-8' --data-binary @-
{"name":"zz-demo.md","content":"# 测试\n\n## 1.1 条款\n仅用于 API 手册演示。\n","visibility":"PUBLIC"}
EOF
```

### 4.2 问答 `POST /api/ask`（需登录）

请求体：

```json
{"question": "退票原因代码 R01 是什么意思？应该怎么处置？", "scene": "payment"}
```

`mode` / `route` 字段仅为兼容前端旧请求而保留，服务端一律忽略。响应 `data` 含 `behavior`、`answer`（最终展示答案）、`local_answer`（本地摘录基线）、`citations`、`confidence`、`tier`、`handoff`、`route`、`model_status`、`fallback_reason`。

- `behavior=handoff` 时 `answer=null`、无 `tier` 字段、`handoff` 包含 `package`（即 `handoff.package`，内含 `question/trigger_reason/evidence/suggested_checks`，与 `web/app.js` 及黄金快照逐字一致）；不调用模型。
- `route=model, model_status=SUCCESS` 时 `answer` 为通过引用编号校验的模型文本，`local_answer` 仍为本地摘录；`behavior/citations/confidence/tier` 始终来自本地判定快照。
- 模型失败时 `answer=local_answer`，`fallback_reason` 给出中文降级说明。
- 每次 HTTP 问答落表 `qa_records`（含模型真实 usage 与估算 tokens 分列）并写 `ASK` 审计；**评测不落表**。

### 4.3 评测 `POST /api/eval/run`（ADMIN / OPERATOR）

请求体 `{"scene":"payment"}`（默认 payment，45 条；service 5 条；compliance 4 条）。

响应 `data` 含 `summary`（`total/passed/pass_rate/answer_pass_rate/handoff_recall/citation_hit_rate/false_handoff_rate/by_category/note`）、`rows`、`bad_cases`。评测使用 classpath 隔离内存快照，与业务表、角色快照、模型代理、审计表完全隔离；**绝不写 `qa_records` 或 `audit_logs`**。

### 4.4 模型配置 `GET /api/config/model`（仅 ADMIN）

```json
{"configured": false, "base_url_host": "", "model": "", "route_mode": "auto",
 "thresholds": {"low": 0.10, "high": 0.35}, "price_per_1k_tokens": 0.01}
```

只回显主机与模型名，绝不回显 `apiKey`。

### 4.5 审计日志查询 `GET /api/audit-logs`（ADMIN / OPERATOR）

| 参数 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `from` | string | 无 | 起始时间，`yyyy-MM-dd` 或 ISO-8601，闭区间 |
| `to` | string | 无 | 结束时间，`yyyy-MM-dd` 或 ISO-8601，闭区间 |
| `action` | string | 无 | 动作精确匹配，如 `ACCESS_DENIED` / `QUERY_AUDIT` |
| `actor` | string | 无 | 仅 ADMIN 生效；OPERATOR 强制为自己的 JWT `sub` |
| `page` | int | `1` | 页码，上限 10000 |
| `size` | int | `20` | 每页条数，上限 100（防大页） |

响应 `data`：

```json
{
  "items": [
    {"id": 12, "event_time": "2026-12-29T18:20:00.123456", "actor": "admin",
     "role": "ADMIN", "scene": "SYSTEM", "action": "QUERY_AUDIT",
     "detail": "查询审计日志 page=1 size=20", "ip": "127.0.0.1", "result": "200"}
  ],
  "total": 12, "page": 1, "size": 20
}
```

`audit_logs` 为 append-only（Mapper 只提供 INSERT 与 SELECT）。已覆盖动作：`LOGIN`、`LOGIN_FAILED`、`ACCESS_DENIED`、`ASK`、`UPLOAD_DOCUMENT`、`DELETE_DOCUMENT`、`LOAD_SAMPLES`、`QUERY_AUDIT`、`MODEL_CALL`。`detail` 做敏感键值脱敏、换行剥离与 1024 字符截断，绝不记录密码、JWT 或模型 API Key。每次查询成功后自身追加一条 `QUERY_AUDIT`。

---

## 5. 环境变量与安全约定

仓库代码与配置文件中不出现任何明文密码或密钥，全部使用 `${ENV:}` 占位；`server/.env` 已被 `.gitignore` 忽略。

| 变量 | 必填 | 说明 |
|---|---|---|
| `PAYKNOW_JWT_SECRET` | 是 | HS256 签名密钥，UTF-8 ≥ 32 字节；缺失或过短启动即失败 |
| `PAYKNOW_JWT_EXPIRE_SECONDS` | 否 | 默认 `7200` |
| `PAYKNOW_ADMIN_PASSWORD_BCRYPT` | 是 | `admin` 账号 BCrypt 哈希 |
| `PAYKNOW_OPERATOR_PASSWORD_BCRYPT` | 是 | `operator` 账号 BCrypt 哈希 |
| `PAYKNOW_READONLY_PASSWORD_BCRYPT` | 是 | `readonly` 账号 BCrypt 哈希 |
| `PAYKNOW_MODEL_BASE_URL` | 否 | OpenAI 兼容接口地址，如 `http://127.0.0.1:9000/v1` |
| `PAYKNOW_MODEL_API_KEY` | 否 | 模型 API Key，env-only，无默认值，不回显 |
| `PAYKNOW_MODEL_NAME` | 否 | 模型名；三者齐备才算 configured |
| `PAYKNOW_MODEL_TIMEOUT_MS` | 否 | 默认 `15000` |
| `PAYKNOW_MODEL_ROUTE_MODE` | 否 | `auto` / `local` / `model`，默认 `auto` |
| `PAYKNOW_PRICE_PER_1K_TOKENS` | 否 | 默认 `0.01` |
| `PAYKNOW_SEED_ENABLED` / `SCENE` / `CREATED_BY` | 否 | 内置样例种子开关与来源 |
| `PAYKNOW_MYSQL_URL` / `USER` / `PASSWORD` | mysql profile | 数据库连接信息 |

生成 BCrypt 哈希（不要把生成的密码或哈希写进仓库文件，直接在启动时注入环境变量；环境变量含 `$2a$10$...`，Bash 中**必须单引号**）：

```bash
# 方式一：Python 已安装 bcrypt 时
python -c "import bcrypt; print(bcrypt.hashpw(b'<你的演示密码>', bcrypt.gensalt()).decode())"

# 方式二：Python 无 bcrypt 时，直接用本项目已下载的 Spring Security crypto jar（JDK 单文件源码）
CP="$(cygpath -w "$HOME/.m2/repository/org/springframework/security/spring-security-crypto/6.4.3/spring-security-crypto-6.4.3.jar");$(cygpath -w "$HOME/.m2/repository/commons-logging/commons-logging/1.3.4/commons-logging-1.3.4.jar")"
printf 'import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;\npublic class GenHash { public static void main(String[] a) { System.out.println(new BCryptPasswordEncoder().encode(a[0])); } }\n' > /tmp/GenHash.java
java -cp "$CP" /tmp/GenHash.java '<你的演示密码>'
```

> CORS 安全提示：`CorsConfig` 当前使用 `allowedOriginPatterns("*")` 以便本地静态源联调；**生产环境应收敛为明确的 Origin 白名单**，不要对任意来源开放带鉴权头的跨域调用。

---

## 6. curl 验收命令（Windows Git Bash 实测可用）

先构造运行期密钥与哈希（只在当前 shell 中存在，不落盘）：

```bash
export PAYKNOW_JWT_SECRET="$(python -c 'import secrets; print(secrets.token_urlsafe(48))')"
# 本机 Python 未安装 bcrypt 时，用 Spring Security crypto jar 生成 BCrypt 哈希（见 §5 方式二）
CP="$(cygpath -w "$HOME/.m2/repository/org/springframework/security/spring-security-crypto/6.4.3/spring-security-crypto-6.4.3.jar");$(cygpath -w "$HOME/.m2/repository/commons-logging/commons-logging/1.3.4/commons-logging-1.3.4.jar")"
printf 'import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;\npublic class GenHash { public static void main(String[] a) { System.out.println(new BCryptPasswordEncoder().encode(a[0])); } }\n' > /tmp/GenHash.java
# 哈希含 $2a$10$，必须用单引号包裹赋值，否则 Bash 会展开 $
export PAYKNOW_ADMIN_PASSWORD_BCRYPT="$(java -cp "$CP" /tmp/GenHash.java '<你的演示密码>')"
export PAYKNOW_OPERATOR_PASSWORD_BCRYPT="$PAYKNOW_ADMIN_PASSWORD_BCRYPT"
export PAYKNOW_READONLY_PASSWORD_BCRYPT="$PAYKNOW_ADMIN_PASSWORD_BCRYPT"

# 本机 JDK 需代理访问 Maven Central；全部测试用 --noproxy '*' 走本地 HTTP
MAVEN_OPTS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=${HTTPS_PROXY##*:}" \
  mvn -f server/pom.xml spring-boot:run -Dspring-boot.run.profiles=dev
```

另开终端验收（因为没有 `jq`，用 `python -c` 提取 token；中文 JSON 用 `--data-binary @-`）：

```bash
# 匿名可达
curl --noproxy '*' -fsS http://127.0.0.1:8080/api/health

# 三角色登录并提取 token（无 jq，用 python -c；--data-binary @- 保 UTF-8 中文）
for ROLE in admin operator readonly; do
  printf '{"username":"%s","password":"%s"}' "$ROLE" '<你的演示密码>' \
    | curl --noproxy '*' -sS -X POST http://127.0.0.1:8080/api/auth/login \
        -H 'Content-Type: application/json; charset=UTF-8' --data-binary @- \
        | python -c "import json,sys; d=json.load(sys.stdin); assert d['code']==0, d; print(d['data']['access_token'])" > "/tmp/token_${ROLE}"
done
TOKEN_ADMIN="$(cat /tmp/token_admin)"
TOKEN_OP="$(cat /tmp/token_operator)"
TOKEN_RO="$(cat /tmp/token_readonly)"

# 跨源 OPTIONS 预检应返回 200 且带 Access-Control-Allow-Origin
curl --noproxy '*' -sS -i -X OPTIONS 'http://127.0.0.1:8080/api/ask' \
  -H 'Origin: http://127.0.0.1:18080' -H 'Access-Control-Request-Method: POST' \
  -H 'Access-Control-Request-Headers: authorization,content-type'

# 三角色审计权限矩阵与分页
curl --noproxy '*' -sS -w '\nHTTP %{http_code}\n' 'http://127.0.0.1:8080/api/audit-logs?page=1&size=5' \
  -H "Authorization: Bearer $TOKEN_ADMIN"
curl --noproxy '*' -sS -w '\nHTTP %{http_code}\n' 'http://127.0.0.1:8080/api/audit-logs?size=5' \
  -H "Authorization: Bearer $TOKEN_RO"
curl --noproxy '*' -sS -w '\nHTTP %{http_code}\n' 'http://127.0.0.1:8080/api/audit-logs?size=5' \
  -H "Authorization: Bearer $TOKEN_OP"

# 评测对照黄金快照（不落表）
printf '{"scene":"payment"}' \
  | curl --noproxy '*' -sS -X POST http://127.0.0.1:8080/api/eval/run \
      -H "Authorization: Bearer $TOKEN_ADMIN" -H 'Content-Type: application/json; charset=UTF-8' \
      --data-binary @- | python -c "import json,sys; print(json.load(sys.stdin)['data']['summary'])"
```

---

## 7. 前端可选对接入口

- `web/index.html`：静态演示版，完全不发起后端请求，照常可用。
- `web-backend/index.html?backend=1`：仅在 `?backend=1` 且 `GET /api/health` 返回 `{"status":"UP"}` 时启用后端模式；JWT 存 `sessionStorage`，角色从 `/api/auth/me` 读取。可选 URL 覆盖：`?backend=1&api=http://127.0.0.1:8080`。
- 后端未启动或没有 `?backend=1` 时，`backend-adapter.js` 完全静默，静态演示功能不受影响；它是可选增强入口，不替代静态演示版。
- `SecurityConfig` 已启用 `.cors(Customizer.withDefaults())`，`CorsFilter` 位于 Security 链前端，跨源 `OPTIONS` 预检在 JWT 鉴权前返回 200；真实请求仍严格鉴权（带 Origin 无 Token 仍 40102）。
