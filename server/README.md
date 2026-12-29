# PayKnow AI Server（Spring Boot 3.4.3）

后端服务实现 P0–P5：四表数据底座、JS 检索算法逐函数移植、JWT 与文档级权限、模型代理与引用校验、审计日志查询与脱敏、端到端全量回归与 H2 MySQL 兼容模式验证。

- 详细接口契约、错误码、环境变量与 curl 验收见 [`../docs/backend-api.md`](../docs/backend-api.md)
- 面向学习者的设计串讲见 [`../docs/java-learning-notes.md`](../docs/java-learning-notes.md)
- 前端可选对接入口见 [`../web-backend/index.html`](../web-backend/index.html)（`?backend=1`）

---

## 1. 环境要求

- JDK 25（`<maven.compiler.release>17</maven.compiler.release>`，本机实测 JDK 25 + Spring Boot 3.4.3 可用）
- Maven 3.10+；若 Maven Central 需要代理，运行时加 `MAVEN_OPTS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=${HTTPS_PROXY##*:}"`

## 2. 构建与测试

```bash
# 全量测试（含黄金门禁、反作弊、JWT 权限矩阵、模型 stub、审计查询、CORS 预检、端到端回归、H2 MySQL 模式）
MAVEN_OPTS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=${HTTPS_PROXY##*:}" \
  mvn -f server/pom.xml test -B

# 单跑某个测试类
MAVEN_OPTS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=${HTTPS_PROXY##*:}" \
  mvn -f server/pom.xml test -Dtest=FullRegressionTest
```

测试环境通过 `TestSecurityInitializer` 在运行时随机生成 JWT 密钥与三账号 BCrypt 哈希，无需手工配置即可跑全量测试；每个 `@SpringBootTest` 类使用独立 H2 内存库，避免多上下文互相污染。

## 3. 启动

启动前必须注入 JWT 密钥与三账号 BCrypt 哈希（缺失或密钥 < 32 字节启动即失败）：

```bash
export PAYKNOW_JWT_SECRET="$(python -c 'import secrets; print(secrets.token_urlsafe(48))')"
# 本机 Python 无 bcrypt 模块时，用项目已下载的 Spring Security crypto jar 生成 BCrypt 哈希
CP="$(cygpath -w "$HOME/.m2/repository/org/springframework/security/spring-security-crypto/6.4.3/spring-security-crypto-6.4.3.jar");$(cygpath -w "$HOME/.m2/repository/commons-logging/commons-logging/1.3.4/commons-logging-1.3.4.jar")"
printf 'import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;\npublic class GenHash { public static void main(String[] a) { System.out.println(new BCryptPasswordEncoder().encode(a[0])); } }\n' > /tmp/GenHash.java
# 哈希含 $2a$10$，Bash 中赋值必须单引号，防止变量展开
export PAYKNOW_ADMIN_PASSWORD_BCRYPT="$(java -cp "$CP" /tmp/GenHash.java '<你的演示密码>')"
export PAYKNOW_OPERATOR_PASSWORD_BCRYPT="$PAYKNOW_ADMIN_PASSWORD_BCRYPT"
export PAYKNOW_READONLY_PASSWORD_BCRYPT="$PAYKNOW_ADMIN_PASSWORD_BCRYPT"

MAVEN_OPTS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=${HTTPS_PROXY##*:}" \
  mvn -f server/pom.xml spring-boot:run -Dspring-boot.run.profiles=dev
```

验收：`curl --noproxy '*' -fsS http://127.0.0.1:8080/api/health` 应返回 `{"status":"UP"}`；H2 控制台在 `/h2-console`。

### Profile 切换

| Profile | 数据库 | 说明 |
|---|---|---|
| `dev`（默认） | H2 内存库 `jdbc:h2:mem:payknow;DB_CLOSE_DELAY=-1` | `spring.sql.init.mode=always` 自动执行 `db/schema-h2.sql`，启用 H2 控制台与幂等样例种子 |
| `mysql` | MySQL 8 | `spring.sql.init.mode=never`（需先手工执行 `db/schema-mysql.sql`），连接串与凭据走 `PAYKNOW_MYSQL_*` 环境变量，关闭 H2 控制台 |

## 4. 环境变量摘要

| 变量 | 必填 | 默认值 | 说明 |
|---|---|---|---|
| `PAYKNOW_JWT_SECRET` | 是 | 无 | ≥32 字节，fail-fast |
| `PAYKNOW_JWT_EXPIRE_SECONDS` | 否 | `7200` | JWT 有效期（秒） |
| `PAYKNOW_ADMIN_PASSWORD_BCRYPT` | 是 | 无 | admin 密码 BCrypt 哈希 |
| `PAYKNOW_OPERATOR_PASSWORD_BCRYPT` | 是 | 无 | operator 密码 BCrypt 哈希 |
| `PAYKNOW_READONLY_PASSWORD_BCRYPT` | 是 | 无 | readonly 密码 BCrypt 哈希 |
| `PAYKNOW_MODEL_BASE_URL` | 否 | 空 | 模型代理 Base URL（env-only） |
| `PAYKNOW_MODEL_API_KEY` | 否 | 空 | 模型 API Key（env-only，无默认密钥，不回显） |
| `PAYKNOW_MODEL_NAME` | 否 | 空 | 模型名；与上面两项齐备才算 configured |
| `PAYKNOW_MODEL_TIMEOUT_MS` | 否 | `15000` | 出站模型调用超时 |
| `PAYKNOW_MODEL_ROUTE_MODE` | 否 | `auto` | `auto` / `local` / `model` |
| `PAYKNOW_PRICE_PER_1K_TOKENS` | 否 | `0.01` | 成本估算单价 |
| `PAYKNOW_SEED_ENABLED` / `SCENE` / `CREATED_BY` | 否 | `true` / `payment` / `system-seed` | 内置样例种子 |
| `PAYKNOW_MYSQL_URL` / `USER` / `PASSWORD` | mysql profile | 见 `application-mysql.yml` | MySQL 连接 |

## 5. 目录结构

```text
server/src/main/java/com/payknow/server/
  PayKnowApplication.java, RegexPatterns.java
  config/      安全链、属性校验、异常兜底、样例种子、CORS、模型属性
  security/    UserPrincipal、DemoUserDirectory、JWT 生成/过滤、401/403 处理器
  controller/  health、auth、documents、ask、eval、config/model、audit-logs
  service/     切分、高亮、摘录、检索、索引、文档、问答、评测、模型代理、审计
  entity/      documents / chunks / qa_records / audit_logs 四表实体
  mapper/      MyBatis Mapper 接口
  dto/         与 Entity 分离的 HTTP 视图对象
server/src/main/resources/
  application*.yml, db/schema-*.sql, mapper/*.xml, samples/**, eval/*.jsonl
server/src/test/resources/golden/**  QA 锁定的黄金快照，禁止改动
server/scripts/                      样例无损抽取与 Node 基线导出脚本
```

## 6. 已知限制

- MySQL 仅完成 DDL 字段一致性校验与 H2 `MODE=MySQL` 兼容模式验证（`FullRegressionTest`），**真实 MySQL 8 实例未联调**，不将其表述为已验证。
- `CorsConfig` 当前 `allowedOriginPatterns("*")` 仅为本地静态源联调便利，生产环境应收敛为明确 Origin 白名单；`SecurityConfig` 已启用 `.cors(Customizer.withDefaults())` 保证预检先于 JWT 鉴权处理，且不放宽鉴权。
- 模型代理默认未配置，此时 `/api/ask` 固定本地摘录；配置后仅支持 OpenAI 兼容 `/chat/completions`。
- 演示账号目录在内存中，生产环境应替换为真实用户体系与持久化密码策略。
- H2 控制台在 dev profile 对匿名放行以便本地学习，生产环境（mysql profile）默认关闭。
- `web/` 与 `server/src/test/resources/golden/**` 为 SHA-256 锁定资产，任何字节改动都会使黄金门禁失效。
- 历史文档说明：`docs/eval-report-2026-12-22.md:49` 写 13 条断言系 2026-12-22 历史记录，当前 `tests/local.test.js` 已扩至 18 条断言；该历史报告保留原样，未作修改。
