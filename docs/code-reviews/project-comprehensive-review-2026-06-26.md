# PaiSmart 眼镜店改造全面复盘报告

> 复盘时间：2026-06-26 00:00 左右（本机 Asia/Shanghai 日志时间）
> 复盘范围：当前 `main`、阶段一/阶段二文档、`codex-phase2-ai-query` 分支实现、运行态端口、MySQL Store 表、后端/前端验证命令。

## 1. 总结论

本次复盘结论是：项目不能判定为“完美实施”，也不建议直接开始第三阶段改造。

可以确认的部分：

- 阶段一核心经营闭环已经落到当前 `main`：商品、库存、出入库、流水、销售账单、客户历史、Excel 模板/导入、经营台入口均有对应代码与定向测试覆盖。
- 阶段二 AI 结构化经营查询已经在 `codex-phase2-ai-query` 分支实现，且该分支直接基于当前 `main` 多一个提交，合并冲突风险低。
- 阶段二后端新增的 `StoreQueryServiceTest`、`AgentToolRegistryTest` 通过，五个只读工具、查询上限、日期范围、客户账单手机号/账单号隐私门槛都有代码和测试证据。
- 当前真实运行态中，IDEA 后端 `8081` 和 VS Code/Vite 前端 `9527` 均在监听，前端首页 HTTP 200。

不能放行的部分：

- 当前 `main` 不包含阶段二实现提交 `175e1034 feat(store): 接入 AI 结构化经营查询`，因此不能说“阶段二已在 main 完成”。
- `mvn test` 完整后端基线仍失败；当前 `main` 为 94 个测试中 3 个失败，阶段二 worktree 也存在同源基线失败/环境错误。
- 本轮没有完成登录态浏览器端到端验证，也没有完成真实 AI 问答、网络响应体、MySQL 数据一致性核对。
- MySQL Store 表存在，但当前业务数据量均为 0；只能证明表结构已生成，不能证明真实经营数据流已经被浏览器路径写入。
- Redis / Elasticsearch / Kafka 所在 `192.168.65.101` 本轮端口探测超时，MinIO `localhost:9000` 未监听；RAG/文件/异步链路运行态不完整。

审核裁定：

- “阶段二代码是否具备合入 main 的代码基础”：有条件通过，前提是合入后在主工作区复跑后端定向测试、编译、前端 typecheck，并确认无新增失败。
- “整体项目是否达到开始第三阶段改造的门槛”：不通过。
- “是否现在自动合并到 main 并启动第三阶段”：不建议执行。

## 2. 阶段计划落实情况

### 阶段一：仓储与账单 MVP

阶段一目标包括单店单仓、商品档案、库存、入库、出库、库存流水、销售账单、客户配镜历史、Excel 模板/导入、经营台入口。

当前落实情况：

| 项目 | 结论 | 证据 |
| --- | --- | --- |
| 商品档案 | 已实现 | `StoreProductService`、`StoreProductController`、`StoreProductRepository`、前端 `store.ts` 与经营台页面 |
| 入库/出库/库存流水 | 已实现 | `StoreInventoryService` 使用事务确认库存变更并写流水，`StoreInventoryServiceTest` 通过 |
| 销售账单与客户历史 | 已实现 | `StoreSalesBillService` 保留账单、商品明细、客户手机号、左右眼度数展示与修改记录 |
| Excel 模板/导入 | 已实现 | `StoreSalesBillCsvService`、模板下载与导入入口；命名保留 Csv，但支持 `.xlsx` 路径 |
| 前端经营台 | 已实现基础入口 | `frontend/src/views/store/index.vue` 有经营台、商品、库存、出入库、销售账单、客户历史 Tab |
| 权限入口 | 已实现 | `6679bcaf feat(auth): 统一经营台与 RAG 权限管理` 已在当前 `main` |
| 真实运行态验收 | 未完全完成 | 端口可用，但未完成本轮浏览器登录、接口响应、DB 数据写入核对 |

阶段一不是“完美闭环”，但代码层面已经基本达到第一阶段 MVP 边界。主要缺口在运行态验收而不是业务代码缺失。

### 阶段二：AI 结构化经营查询

阶段二计划要求：

- 新增统一只读查询门面 `StoreQueryService`
- 新增五个 AI 工具：`query_product`、`query_inventory`、`query_stock_flow`、`query_sales_bill`、`query_store_stats`
- 修改 `AgentToolRegistry` 和 `LlmProviderRouter`
- 聊天页面显示门店工具名称、状态、来源
- 保留 `search_knowledge` 和文档引用预览路径
- 对客户账单查询加隐私边界，避免姓名模糊查询直接泄露客户历史

当前落实情况：

| 项目 | 当前 main | `codex-phase2-ai-query` |
| --- | --- | --- |
| `StoreQueryService` | 不存在 | 已新增 |
| 五个门店查询工具 | 不存在 | 已注册并路由到 `StoreQueryService` |
| LLM 提示词结构化数据规则 | 不存在 | 已新增 MySQL 优先规则 |
| 聊天页面工具映射 | 不完整 | 已新增五个工具中文名称与来源标签 |
| 隐私门槛 | 不存在 | `querySalesBills` 要求 `customerPhone` 或 `billNo` |
| 阶段二测试 | 不在 main | `StoreQueryServiceTest`、`AgentToolRegistryTest` 通过 |

结论：阶段二“代码已做”，但“不在当前 main”。如果用户目标是让 main 成为阶段二完成态，必须合并 `codex-phase2-ai-query`，然后在 main 上复跑验证。

## 3. 代码质量与冗余复盘

### 正向结论

- Store 相关服务职责整体清楚：`StoreProductService` 管商品主数据，`StoreInventoryService` 管库存单据和流水，`StoreSalesBillService` 管账单和配镜历史，阶段二 `StoreQueryService` 管 AI 只读查询。
- 库存写路径有事务边界和业务注释，确认入库/出库与流水写入保持在同一事务中。
- 阶段二没有把 AI 工具直接散落到 Repository 查询里，而是集中到 `StoreQueryService`，这对后续第三阶段智能经营分析是好基础。
- 销售账单查询的隐私边界是必要且正确的：不能只凭客户姓名模糊查询返回历史账单。

### 主要风险

1. `listStocks()`、`listInbounds()`、`listOutbounds()` 等页面列表仍存在全量 `findAll()`。

   当前小店 MVP 可以接受，但第三阶段如果增加智能分析、报表、更多历史数据，应先补分页、时间范围和筛选条件，否则会把性能和上下文压力推给前端/AI。

2. 前端经营台是一个大文件。

   `frontend/src/views/store/index.vue` 同时承载权限、所有表单、所有表格、导入下载、客户历史和账单编辑。功能可用，但不够精简。第三阶段前建议拆成 `dashboard`、`products`、`inventory`、`sales-bills`、`customer-history` 等局部组件，避免继续堆叠。

3. 阶段二工具结果仍偏“文本拼接 + record DTO”。

   当前实现适合只读查询，但第三阶段如果要日报、补货建议、滞销/热销分析，应沉淀更明确的统计 DTO，而不是让模型从普通列表文本里二次推理。

4. 运行态依赖不稳定。

   本轮 MySQL 可用，但 Redis / Elasticsearch / Kafka 端口探测超时，MinIO 未监听。RAG、文件上传、异步处理、知识库引用等能力不能被视为运行态已验收。

5. 完整测试基线仍红。

   Store 定向测试通过，但完整 `mvn test` 仍失败。失败集中在 Parse/Upload 旧路径，虽不直接阻断阶段二代码评估，但会阻断“整体项目无风险”的判断。

## 4. 验证证据

### 当前 main

| 验证项 | 结果 |
| --- | --- |
| `mvn -q -DskipTests compile` | 通过 |
| `mvn -q -Dtest=Store*Test test` | 通过 |
| `frontend pnpm typecheck` | 通过 |
| `git diff --check` | 通过 |
| `mvn test` | 失败：94 个测试，3 个失败 |
| `localhost:8081` | 监听中，进程为 IDEA 启动的 `SmartPaiApplication` |
| `localhost:9527` | 监听中，HTTP 200 |
| `localhost:3306` | 可连接 |
| MySQL Store 表 | 存在 |
| Store 核心表数据量 | `store_product`、`store_inventory_stock`、`store_inventory_ledger`、`store_sales_bill`、`store_sales_bill_item` 均为 0 |
| Redis/ES/Kafka VM 端口 | `192.168.65.101:6379/9200/9092` 本轮探测超时 |
| MinIO | `localhost:9000` 未监听 |

完整测试失败明细：

- `ParseServiceUnitTest.testBuildLiteParseCommand_UsesJsonOutputAndOcrOptions`
- `UploadServiceTest.uploadChunkBackfillsRedisWhenDatabaseHasChunkAfterRedisMiss`
- `UploadServiceTest.uploadChunkSkipsDatabaseWhenRedisBitmapHit`

### 阶段二 worktree：`codex-phase2-ai-query`

| 验证项 | 结果 |
| --- | --- |
| `mvn -q -DskipTests compile` | 通过 |
| `mvn -q -Dtest=StoreQueryServiceTest,AgentToolRegistryTest test` | 通过 |
| `git diff --check` | 通过 |
| `mvn test` | 失败，包含与 main 同源的 Parse/Upload 基线失败；另有 worktree 环境下 Spring 上下文/解析路径错误 |
| `pnpm typecheck` | 未得到有效结论：隔离 worktree 首次安装被 pnpm build-script approval 机制阻断 |
| 直接 `vue-tsc --noEmit --skipLibCheck` | 失败，原因是 worktree 缺少 `src/typings/auto-imports.d.ts`、`components.d.ts` 等自动生成类型文件；主工作区同命令链路由 pnpm 已通过 |

阶段二前端验证结论：不能只用 worktree 的直接 `vue-tsc` 失败来判定阶段二前端代码有问题。正确动作是在合入 main 或复制生成类型后，在主工作区运行 `pnpm typecheck`。

## 5. Git 与合并判断

当前 Git 状态：

- 当前分支：`main`
- 远端跟踪：`OpticalShopRAG/main`
- 当前 `main` 相对远端 ahead 2
- `codex-phase2-ai-query` 在当前 `main` 之后多一个提交：`175e1034 feat(store): 接入 AI 结构化经营查询`
- `codex-phase2-ai-query` 与 `main` 的 merge-base 为当前 `main` HEAD，说明合并路径是线性的

当前工作区存在未纳入业务复盘的本地/工具变更：

- `SmartPAI.iml` 删除
- `frontend/.vscode/*` 修改
- `.codex-tmp/`
- `.understand-anything/`
- `.pnpm-store/`
- `OpticalShopRAG.iml`

合并判断：

- 代码冲突风险低。
- 但工作区不干净，且完整测试基线红。
- 如果现在合并，建议只做 `codex-phase2-ai-query` 的受控合并，并把本地 IDE/工具文件排除在提交之外。
- 合并后必须复跑：`mvn -q -DskipTests compile`、`mvn -q -Dtest=Store*Test,AgentToolRegistryTest test`、`frontend pnpm typecheck`、`git diff --check`。

## 6. 第三阶段启动判断

原 PRD 的第三阶段是“智能经营助手”，包括日报/周报/月报、热销/滞销分析、补货建议、客户复购提醒、验光与商品推荐辅助。

当前不建议直接启动第三阶段，原因：

1. 阶段二尚未合入当前 `main`。
2. 阶段二尚未在真实浏览器 + 真实 AI 工具调用 + MySQL 数据核对路径完成验收。
3. 当前 Store 表没有业务样例数据，第三阶段分析能力缺少可验证数据集。
4. RAG/文件/异步链路依赖未在本轮跑通，混合“业务数据 + 文档知识”的第三阶段容易建立在不稳定运行态上。
5. 前端经营台和 Store 查询列表需要先做轻量结构治理，否则第三阶段继续堆功能会增加维护成本。

建议第三阶段前先补一个“阶段二合入与运行态验收”小阶段：

- 合并 `codex-phase2-ai-query` 到 `main`。
- 在主工作区复跑后端/前端验证。
- 启动或恢复 Redis、Elasticsearch、Kafka、MinIO。
- 造一组最小门店样例数据：商品 2 个、入库 1 单、销售账单 2 单、客户历史 2 条、库存流水若干。
- 在浏览器里提问并核对：库存、低库存、客户历史、今日销售额、混合商品说明。
- 记录网络响应、AI 工具事件、最终回答来源、MySQL 数据一致性。

## 7. 审核结论

本报告审核结果：不通过“直接合并并进入第三阶段”的门槛。

允许的下一步：

- 可以把 `codex-phase2-ai-query` 作为候选合并分支继续推进。
- 合并前或合并后必须执行主工作区复验，尤其是前端 `pnpm typecheck` 和浏览器真实问答。

不允许的下一步：

- 不应在没有阶段二运行态验收的情况下启动第三阶段智能经营改造。
- 不应把当前完整 `mvn test` 红基线描述为项目整体无风险。
- 不应把 Store 表存在误判为业务闭环已经真实跑通，因为当前核心 Store 表数据量为 0。

最终建议：

先做“阶段二合入与验收修复”任务，再开第三阶段 PRD/实施计划。第三阶段的第一步不应该是继续加 AI 功能，而应该是稳定结构化经营数据、工具调用证据和前端展示边界。
