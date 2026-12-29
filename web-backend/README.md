# web-backend：PayKnow AI 可选后端对接入口

这是 P4 的**可选增强入口**，`web/` 下四个静态文件（`index.html`、`app.js`、`data.js`、`styles.css`）保持零字节改动，本目录只新增入口页与适配器。

## 使用方式

1. 按 `server/README.md` 启动 Spring Boot 后端（默认 `http://127.0.0.1:8080`）。
2. 打开 `web-backend/index.html?backend=1`（可用 `&api=http://127.0.0.1:8080` 覆盖后端地址）。
3. 仅在 `?backend=1` 且 `GET /api/health` 返回 `{"status":"UP"}` 时启用后端模式；在顶部登录条输入演示账号密码，成功后 JWT 存 `sessionStorage`，角色从 `/api/auth/me` 读取。

## 行为边界

- 无 `?backend=1`，或后端未启动时：不发起任何业务请求、不输出控制台错误、静态演示功能照常可用。
- 后端模式复用 `../web/app.js`、`../web/data.js`、`../web/styles.css` 的渲染函数与样式；通过 `cloneNode` 剥离静态事件监听后绑定服务端接口，不改 `web/` 任何字节。
- 对接范围：文档列表/上传/删除/载入示例、提问（展示 `answer`，用 `local_answer` 与 `fallback_reason` 做黄金对齐与降级提示）、评测、审计日志报告；模型路由与配置由服务端环境变量控制，前端不直连模型 API。
- 从独立静态源访问后端时，服务端 `SecurityConfig` 已启用 `.cors(Customizer.withDefaults())`，`OPTIONS` 预检在 JWT 鉴权前返回 200，真实请求仍严格鉴权；生产环境应将 `CorsConfig` 的 `allowedOriginPatterns("*")` 收敛为白名单。
- 本入口不替代 `web/index.html` 静态演示版；静态版依旧独立运行、零后端请求。
