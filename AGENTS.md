# AGENTS.md

This file is the agent-facing working agreement for the `PaiSmart` repository.

## Purpose

PaiSmart (派聪明) is an enterprise AI knowledge management system built around a RAG workflow:

- Spring Boot backend
- Vue 3 + TypeScript frontend
- MySQL for primary persistence
- Redis for cache/session/short-lived chat context
- Elasticsearch for retrieval
- Kafka for async file processing
- MinIO for object storage

Use this file as the first repo-local reference before making changes.

## First Read

When a new agent thread starts in this repo, check these in order:

1. `AGENTS.md`
2. `CLAUDE.md`
3. repo root `.env` and `src/main/resources/application*.yml`
4. `frontend/.env*`
5. current runtime state: frontend dev server, backend process, ports, and browser behavior

Do not assume generic Spring Boot conventions before checking the actual local setup.

## 多个 Agent 并行工作

- 按上述顺序核对。当前上下文已有同一版本的完整指引时，无需再把全文输出到会话。配置只回报任务相关的非敏感项，端口和运行状态按需重新实测。
- 按文件明确写入范围。需要同时写入 `target/`、生成的类型声明或检查缓存时，使用独立工作树。只读审查可共享同一份代码。
- 每个 Agent 先验证负责的部分。汇总改动后由一人执行适用的全量检查，记录对应版本、命令、退出码和跳过项。代码或配置变化后，重新验证受影响的结果。
- 搜索时从目标目录开始，避免用 `Get-ChildItem -Recurse` 遍历整个仓库或 `frontend` 后才排除依赖和构建产物。例如查 Vue 调用点用 `rg -n -F -g '*.vue' -e useAuthStore frontend/src`，缺少 `rg` 时用 `git grep --untracked -n -F -e useAuthStore -- 'frontend/src/*.vue'`。这两种写法会跳过被忽略的未跟踪文件，排查生成文件时直接指定文件路径。
- 长日志留在本地，先返回失败摘要与定位信息，再按需展开上下文。

## Local Runtime Rules

### Backend

This project is typically run from the IDE with hot deployment.

Important:

- Do not restart the backend by default.
- After changing Java code, prefer compiling to trigger hot reload:

```bash
mvn -q -DskipTests compile
```

- Only attempt a manual restart if the user explicitly asks for it or if runtime evidence proves hot reload is not active.
- 等待本机 HTTP 就绪时，用 `node scripts/wait-local-http.mjs backend` 检查 8081 上的 `/test.html`，或用 `frontend` 检查 9527 上的首页，避免固定休眠。
- 可用 `--port` 和 `--timeout-ms` 调整端口和默认 30 秒的上限。仅验证静态页可用，仍需核实热更新和业务响应。

### Frontend

The frontend is usually already running in dev mode.

Preferred validation target:

```text
http://localhost:9527
```

Do not waste time on full rebuild/deploy loops when the local dev server is already live.

### Browser Verification

For UI or interaction bugs, verify in a real browser.

Common pages:

- `http://localhost:9527/#/chat`
- `http://localhost:9527/#/chat-history`

When validating frontend issues:

1. open the real page
2. inspect network requests and response bodies
3. inspect console output
4. only then decide whether the bug is frontend, backend, data, or environment

## Configuration Sources

### Backend config

Primary local config comes from:

- repo root `.env`
- `src/main/resources/application.yml`
- `src/main/resources/application-dev.yml`

Typical local values include:

- MySQL on `localhost:3306`
- Redis on `localhost:6379`
- backend on `localhost:8081`

The local `.env` may contain values with special characters. Do not casually `source .env` in shell snippets unless you know the contents are shell-safe.

### Frontend config

Primary frontend config comes from:

- `frontend/.env`
- `frontend/.env.test`
- Vite proxy/runtime env

In local dev, the frontend proxies backend requests through the Vite dev server, so browser network requests may appear as:

- `/proxy-default/...`

even though the backend target is `http://localhost:8081/api/v1`.

## Repo-Specific Engineering Notes

### Chat history

- Redis is for short-lived chat context and session state.
- Persistent history must live in MySQL.
- When debugging chat history, inspect all three layers:
  - browser request/response
  - backend controller/service path
  - database contents

Do not stop at “frontend shows empty”; verify whether:

- the request was sent
- the backend returned an empty array
- the database actually contains rows
- the running backend has loaded the latest code

### Multi-tenant behavior

PaiSmart uses organization tags and user/org relationships.

When changing queries or admin views, verify whether filtering is driven by:

- user identity
- org tag
- role
- explicit query params

Do not assume “missing data” is only a UI issue; it may be an unintended filter.

### References / retrieval evidence

If a chat response contains reference mappings, preserve them through persistence and history rendering. Do not regress the reference preview path when changing chat history storage.

## Preferred Commands

准备推送后立即开 PR 时，可用 `codex/pr/<主题>` 分支。该前缀只在 PR 创建、重新打开或更新时触发 CI，单独推送不会触发。需要在开 PR 前取得分支检查结果时，请用其他前缀。

### Backend

Compile only:

```bash
mvn -q -DskipTests compile
```

Run tests when needed:

```bash
mvn test
```

### Frontend

Targeted lint:

```bash
cd frontend && pnpm exec eslint <file>
```

Type check:

```bash
cd frontend && pnpm typecheck
```

## Editing Guidance

- Preserve existing repo patterns.
- Prefer minimal, end-to-end fixes over speculative refactors.
- If a change touches frontend and backend behavior, verify both sides.
- If a fix depends on runtime state, re-run the natural validation path after the change.

## 文档语言硬约束

- 项目文档、PRD、设计规格、实施计划、评审报告、复盘报告、验收记录等仓库内 Markdown 产物默认必须使用中文撰写。
- 代码符号、文件路径、命令、API 名称、类名、方法名、表名，以及 `RAG`、`REST API`、`WebSocket`、`Pinia`、`CI/CD` 等常用技术术语，在中文上下文中保留英文更清楚时可以保留英文。
- 除非用户明确要求英文版本，否则不要用英文编写仓库内 Markdown 交付物。

## Database, Entity, and Code Comment Standards

When adding or changing database structures:

- Every newly added table and column must include a clear database comment.
- Column comments must explain the business meaning, expected value shape, and important constraints when they are not obvious.
- For enum/status/code fields, document the allowed values and their meaning either in the column comment, migration/DDL note, or adjacent code enum.
- For monetary, quantity, degree, date, and audit fields, make the unit, precision, and lifecycle clear in the comment.

When adding or changing Java entity classes:

- Every persistent entity property must have a standard field comment that explains what the property represents.
- Entity comments should describe business meaning, not merely repeat the Java field name.
- If a field mirrors a database column with non-obvious semantics, keep the entity comment consistent with the database column comment.
- For relationships, snapshot fields, and derived display fields, explain why the field exists and whether it is authoritative or only for display.

When implementing code:

- Add concise comments for key business logic, especially transaction boundaries, inventory changes, bill mutation history, permission filters, AI/RAG source selection, and data consistency checks.
- Avoid noisy comments that restate obvious code.
- After writing each method, review that method once for comment coverage: key branches, side effects, and non-obvious rules should be understandable without reading unrelated files.
- Do not leave vague comments such as "handle data" or "process logic"; name the actual business rule being protected.

## What To Avoid

- Do not assume restart-first backend workflows.
- Do not assume Redis means durable persistence.
- Do not claim a UI issue is fixed without checking the live page.
- Do not change shell startup files or global environment for temporary repo tests.
- Do not rely only on source inspection when runtime evidence is cheap to collect.

## Done Criteria

A task is not complete if any of these are still unclear:

- which runtime is active
- whether the latest code is actually loaded
- what the browser request returned
- whether the backing data store contains the expected data

For this repo, “done” usually means:

1. code changed
2. backend compiled
3. browser re-tested
4. network response confirmed
5. any relevant DB/Redis state checked when the symptom is data-related
