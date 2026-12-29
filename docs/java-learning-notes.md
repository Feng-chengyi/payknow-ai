# PayKnow AI Java 后端学习笔记（按 P0–P4 串讲）

这份笔记不是接口清单（接口见 `docs/backend-api.md`），而是把「为什么这么设计、面试怎么讲、踩过哪些坑」按数据流串起来，帮助从前端/静态演示理解到 Spring Boot 服务端实现。

---

## 0. 全局一句话

PayKnow AI 的服务端不是「把 JS 搬到 Java 就完事」，而是围绕 **证据可追溯、行为可复现、权限不可绕过、评测不可污染** 四个目标搭建的：先保证 45 条评测与 49 问黄金逐字一致，再逐层叠加 JWT、模型代理与审计查询，每层都不破坏上一层的不变量。

---

## 1. P0：数据底座与四张表

数据流：`web/data.js`（唯一权威样例源）→ `server/scripts/extract_samples.js` → `samples/**/*.md` + `eval/*.jsonl` → `SampleDataLoader` 幂等入库 → `documents` / `chunks`。

**为什么只有四张表，不建第五张？**

| 表 | 职责 | 关键设计 |
|---|---|---|
| `documents` | 文档元数据与正文 | `name UNIQUE` 对齐 JS 以文件名为 Map 键的同名覆盖；`visibility` 支撑三档角色可见性 |
| `chunks` | 条款切分片段 | `sequence` 从 0 起，固定 `ORDER BY d.id ASC, c.sequence ASC`，保证重建顺序与 JS `flatMap` 一致；**不存 `_tf`/`_matchReasons`**（那是按请求计算的临时状态） |
| `qa_records` | 问答与模型用量合并 | `prompt_tokens/completion_tokens/total_tokens/estimated_tokens/model_duration_ms/model_status/fallback_reason` 全在这张表，避免为模型日志单开第五张表；真实 usage 与估算 tokens 分列，便于成本核对 |
| `audit_logs` | append-only 审计 | Mapper 只暴露 INSERT 与 SELECT，代码层禁止 UPDATE/DELETE；支撑「谁在何时做了什么」与越权取证 |

**幂等种子怎么讲？** `SampleDataLoader` 按 `name` 查找已有文档，若正文完全一致就跳过，避免重复启动产生重复 chunks；同名但正文变化才更新并重建 chunks。同时 `extract_samples.js` 用 Node 加载 `web/data.js` 的 `global.window`，保证落盘正文与前端原文 SHA-256 逐字一致，不手工抄样例。

---

## 2. P1：JS → Java 检索算法逐函数移植（决策 A）

链路：`tokenize → chunkDocument → highlightTerms → splitUnits → sentenceScore → excerptFor → rebuild/search → citationOf/handoff/askLocal → runEval`。

**为什么选择「严格复刻 JS 行为」而不是顺手修 bad case？** 用户明确决策 A：`service` 4/5（`svc-003`）、`compliance` 3/4（`cmp-003`）是 JS 既有行为，必须原样复刻，否则 Java 与前端基线不可比，后续优化也失去参照。先对齐、再优化，是工程上更稳妥的顺序。

面试可讲的几个关键细节：

1. **Unicode flag 逐正则分开**：JS `trim()` / `\s` 认全角空格 U+3000，Java 要用 `strip()` 与 `Pattern.UNICODE_CHARACTER_CLASS`；但 `CODE_RE=\b([A-Z]\d{2})\b` **绝不能**开这个 flag，否则中文变成 word 字符，「代码R01是」的 `\b` 失配。集中到 `RegexPatterns.java` 管理，避免散落踩坑。
2. **非标准 idf 双侧相乘**：`qVec[t]=qTf[t]*(idf[t]??1)`，`dot=Σ qVec[t]*c._tf[t]*(idf[t]??1)`。照抄 JS 公式，而不是改成标准余弦；加权顺序也不能换（写 `match_reasons` 之后才加标题 token +0.02）。
3. **不可变快照 + 请求级状态**：`RetrievalIndex.Snapshot` 持有 chunks / idf / knownCodes，`match_reasons` 按请求生成，绝不写回共享 chunk；高并发下不会串结果。
4. **评测隔离快照**：`EvalService` 从 classpath `samples/**`、`eval/*.jsonl` 构建独立内存快照，该快照的 `idf` 同时供搜索与 `sentenceScore` 使用；上传干扰文档或删光业务文档都不改变评测结果（反作弊 1/2/3）。
5. **黄金比对零容差**：除规范允许的 `1e-4` 浮点字段外逐字相等；严格区分 `citation_hit` 的 `null` 与 `false`；handoff/clarify 不包含 `tier` 字段（Jackson 全局 `NON_NULL` 恰好对齐）。

---

## 3. P2：JWT 与三档不可变角色快照

**为什么不能用「一个全局可变 visibilityTier 字段」？** 并发请求下，A 请求设为 ADMIN_ONLY、B 请求设为 PUBLIC，检索时会串层泄漏。P2 改为 `Map<String, Snapshot>` 三份独立不可变快照：`PUBLIC` / `OPERATIONS` / `ALL`，由 `UserPrincipal.visibleScope()` 按需取用；`ALL` 兼容重载改为包级私有 `@Deprecated`，HTTP 路径必须显式传 `UserPrincipal`。

**fail-fast 安全配置**：`PAYKNOW_JWT_SECRET` 无默认值且 ≥32 字节，缺失或过短时 `PayKnowProperties.validateSecurityConfig()` 直接抛异常中止启动；BCrypt 哈希同样由环境变量注入，测试通过 `TestSecurityInitializer` 运行时随机生成，仓库里不出现明文密码或密钥。

**三层权限如何讲？**

1. 无状态 JWT 链：Bearer 验签/验期后构造 `UserPrincipal` 写入 `SecurityContextHolder`；401/403 统一 JSON 并写 `ACCESS_DENIED`。
2. `@PreAuthorize` 方法级：Controller 声明角色，避免遗漏。
3. 行级：`DocumentAccessGuard` 约束上传 `visibility` 与增删改，`DocumentMapper.xml` 的 `<sql id="visibilityFilter">` 过滤查询；请求体里的 `role` / `createdBy` 一律忽略，`createdBy` 只取 JWT `sub`。

**关于 CSRF 与 H2 控制台**：无状态 Bearer JWT 不依赖 Cookie，因此全局关闭 CSRF；`/h2-console/**` 通过 `frameOptions(SAMEORIGIN)` 放行 iframe，保持 P0 验证过的 HTTP 200。同时排除 `UserDetailsServiceAutoConfiguration` 并显式禁用 `httpBasic`/`formLogin`，消除 Spring 默认生成密码的噪音。

---

## 4. P3：模型代理、引用校验与最终展示答案

**路由决策**：只对 `behavior=answer` 进入模型路由；handoff / clarify / READONLY 强制 local；`route-mode` 只认服务端环境变量，请求体 `mode/route` 一律忽略。`buildModelMessages` 逐字对齐 JS，且只包含当前角色快照产生的引用，绝不把 ADMIN_ONLY 片段发往外部模型。

**引用校验**：`callModel` 用 JDK `HttpClient`、`temperature=0`，校验输出含 `1 <= n <= citations.size()` 的 `[n]`；无引用或 HTTP 401/429/404/超时均映射中文 `fallback_reason`，降级为本地摘录。API Key 只写入出站 `Authorization` 头，绝不出现在日志、异常或 `GET /api/config/model` 响应中。

**一个真实踩过的语义坑**：最初机械套用「反作弊 4：黄金 answer 不变」，导致 `route=model, model_status=SUCCESS` 时 `/api/ask` 仍返回本地摘录，模型代理对 API 调用方不可见。修正为清晰的分工：

- `AskResponse.answer` = 最终展示答案（SUCCESS 为模型文本，降级/本地为本地摘录）；
- `AskResponse.local_answer` = 始终为本地摘录，供黄金比对与排障；
- `qa_records.answer` = 存最终展示答案；
- 黄金校验区分降级态与 SUCCESS 态，SUCCESS 态校验 `answer` 为模型文本、`local_answer` 为黄金本地摘录。

这个坑很值得在面试里讲：**回归门禁要保护「不变量」，但不能把新功能的可见输出也一并锁死**。

---

## 5. P4：审计查询、脱敏与前端可选对接

**为什么审计写入失败不能阻断主流程？** 审计是取证设施，不是业务前置条件；`AuditService.record` 捕获异常并只记 warn，避免数据库抖动导致上传/提问整体失败。

**查询自身为什么写一条 `QUERY_AUDIT`？** append-only 审计要能回答「谁查过审计」，形成闭环；实现上先查询再记录自身，保证本次分页结果与 `total` 稳定可复现。

**OPERATOR 越权如何防？** `@PreAuthorize` 挡住 READONLY（40301 + `ACCESS_DENIED`）；`AuditService.query` 对 OPERATOR 强制 `actor = UserPrincipal.username`，即使请求 URL 里传了 `actor=admin` 也无效。分页 `size` 上限 100、`page` 上限 10000，防大页拖垮数据库。

**脱敏策略**：`detail` 中 `apiKey/secret/password/token/Bearer` 后的值替换为 `***`，`sk-` 密钥与 JWT 三段串整体替换为 `***`，剥离换行防日志注入，超出 1024 字符截断。

**评测零写入**：`/api/eval/run` 始终不经过 `AskService.ask` 或 `AuditService`，测试断言评测前后 `qa_records` 与 `audit_logs` 行数完全不变——保证「示例分数」与「真实运行数据」不互相污染。

**前端零字节改动的对接方式**：`web-backend/index.html` 复用 `../web/app.js`、`../web/data.js`、`../web/styles.css`，`backend-adapter.js` 与 `app.js` 同处全局词法作用域，直接复用渲染函数；通过 `cloneNode(true)` 替换 DOM 节点剥离静态监听器，再绑定后端接口。仅在 `?backend=1` 且 `/api/health` 成功时激活；JWT 存 `sessionStorage`（不写 localStorage），角色从 `/api/auth/me` 读取。静态 `web/index.html` 照常独立运行、零后端请求。

**CORS 预检为什么会被鉴权拦住？** 浏览器跨源带 `Authorization` 头发请求前会先发 `OPTIONS` 预检。Spring Security 过滤器链位于 DispatcherServlet 之前，而 `CorsConfig` 的 `WebMvcConfigurer` 映射是在 DispatcherServlet 内生效的；因此必须额外在 `SecurityConfig` 启用 `.cors(Customizer.withDefaults())`，让 `CorsFilter` 排在 `JwtAuthenticationFilter` 之前。此前只有 `/api/auth/login`（匿名放行）预检成功，其余受保护接口全被 40102 短路，这就是典型的「过滤器链顺序」问题。启用 CORS 后，预检只处理 `OPTIONS` 与响应头，真实请求仍完整走 JWT 与 `@PreAuthorize`，`CorsPreflightTest` 以「带 Origin 无 Token → 40102」守住不放宽鉴权的边界；`allowedOriginPatterns("*")` 仅用于本地联调，生产应收敛为白名单。

---

## 5.5 P5：全量回归与 MySQL 兼容边界

**端到端回归为什么写一条连续链路，而不是分散断言？** `FullRegressionTest` 把登录、上传、切分与三档索引重建、带引用提问、`qa_records` 落表、越权拒绝、评测零写入、审计矩阵、CORS 预检串成一条真实业务流程，能暴露单测看不到的数据流与状态同步问题（例如事务提交后索引是否真的重建、上传的 `created_by` 是否来自 JWT）。每个 `@SpringBootTest` 使用独立 H2 内存库，避免上下文交叉污染。

**H2 MySQL 兼容模式能证明什么、不能证明什么？** 在 `jdbc:h2:mem:payknow_mysql_mode;MODE=MySQL;DATABASE_TO_LOWER=TRUE` 执行 `schema-mysql.sql` 与 `LIMIT/OFFSET` 分页，能证明 DDL 语法与分页形态在 MySQL 兼容语义下可执行；但它**不等于真实 MySQL 8 实例联调**（字符集、排序规则、连接池、事务隔离等仍需真实实例验证），交付说明中必须如实标注。

> 历史记录说明：`docs/eval-report-2026-12-22.md:49` 写 13 条断言系 2026-12-22 历史记录，当前 `tests/local.test.js` 已扩至 18 条断言；该历史报告保留原样。

---

## 6. 面试 30 秒串讲模板

> 我把 PayKnow AI 从纯前端静态演示做成可验证的 Spring Boot 后端：先用四张表把样例文档无损入库，逐函数复刻前端检索算法并用黄金快照做零容差回归；再叠加三份按角色隔离的不可变检索快照与 fail-fast JWT，做到请求体角色无效、ADMIN_ONLY 四路径不泄漏；然后接 OpenAI 兼容模型代理，只把当前角色引用放进 prompt 并校验 `[n]` 引用编号，失败降级本地摘录；最后补齐 append-only 审计查询与脱敏，提供 `web-backend/` 可选对接入口而不改动任何 `web/` 文件。评测全程走 classpath 隔离快照，绝不写 `qa_records` 和 `audit_logs`，保证示例分数可复现。

---

## 7. 推荐阅读顺序（代码位置）

1. `server/src/main/java/com/payknow/server/config/SampleDataLoader.java` — 幂等种子与样例溯源
2. `server/src/main/java/com/payknow/server/service/RetrievalIndex.java` — 三份不可变角色快照
3. `server/src/main/java/com/payknow/server/service/AskService.java` — 本地判定主流程 + 模型路由 + `qa_records` 落表
4. `server/src/main/java/com/payknow/server/service/AuditService.java` — 行级权限、脱敏、append-only 查询
5. `server/src/test/java/com/payknow/server/EvalAlignmentTest.java` — 黄金门禁与反作弊怎么写
