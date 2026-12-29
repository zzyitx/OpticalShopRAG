# PaiSmart 开发索引

仓库约定见 [AGENTS.md](AGENTS.md)。如果已在当前上下文核对过同一版本，直接沿用。先查本地配置和运行状态，再选下面的入口。开发环境的端口、服务地址和账号以实际配置为准。

## 按任务定位

后端从 `src/main/java/com/yizhaoqi/smartpai/` 进入，启动类为 `SmartPaiApplication`。

在 PowerShell 中已知行号时，可一次读取多个源码片段，例如 `./scripts/Read-SourceLines.ps1 frontend/src/main.ts:1-15 frontend/src/main.ts:30-45`。支持 `.java`、`.ts`、`.vue` 和 `.mjs`，从第 1 行起算，包含首尾行，超出文件末尾时截断。只在本次调用中复用文件内容。

| 任务 | 主要入口 |
| --- | --- |
| 对话与历史 | `handler/ChatWebSocketHandler`、`service/ChatHandler`、`service/ConversationService`、`frontend/src/views/chat*` |
| 上传、解析、向量化 | `consumer/FileProcessingConsumer`、`service/DocumentService`、`service/ParseService`、`service/VectorizationService` |
| 检索与模型 | `service/HybridSearchService`、`service/ElasticsearchService`、`client/DeepSeekClient`、`client/EmbeddingClient` |
| 身份与组织权限 | `config/SecurityConfig`、`service/UserService`、`repository/`、`frontend/src/router/` |
| 前端请求与状态 | `frontend/src/service/`、`frontend/src/store/`、`frontend/vite.config.ts` |

## 运行与验证

- 本机服务可能未启动时，用 `node scripts/check-local-ports.mjs` 并发检查 9527、8081，或指定最多 8 个端口，如 `node scripts/check-local-ports.mjs 3306 6379 9200 9092 9000`。每个端口的 IPv4、IPv6 回环任一连通即通过，单次限时 300 毫秒。全部通过返回 0，有端口未连通返回 1，参数错误返回 2。仍需核对监听进程、HTTP 响应和浏览器行为。
- 后端使用 Java 17 和 Maven。根目录执行 `mvn -q "-Dtest=UserServiceTest" test` 可验证单个测试类，按改动范围补充全量检查。构建配置见 `pom.xml`，测试配置见 `src/test/resources/`。
- 前端在 `frontend` 下操作。按 `package.json` 选择 Node.js 和 pnpm，运行 `pnpm install --frozen-lockfile`。新工作树缺少自动导入和组件类型声明时，先用 `pnpm build:test` 生成。已有开发服务时按 `AGENTS.md` 验证。
- 需要自建中间件时先核对 `docs/docker-compose.yaml`，避免与已有实例争用端口。完整检查顺序和隔离 MySQL 参数见 `.github/workflows/ci.yml`。
