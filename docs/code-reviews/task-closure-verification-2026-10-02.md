# 前序安全任务验证与收尾记录

## 验证范围与结论

本轮以当前 `main` 最新提交 `b5a7bb8a2f05737f8ff7d2ab66986fbfb3df8c95`（库存并发、Flyway 迁移及 OCR 代理边界验证）作为前序任务范围。用户尚未确认是否另指眼镜店完整进销存升级；本记录不代表后续功能计划已经实施完成。

**代码编译、自动化测试及 Vite 代理验收通过；本地业务运行验收尚未完成。** 当前业务库仍缺少 V2 库存流水幂等结构，前后端未运行，不能将本轮检查标记为完整运行态验收。

## 本轮实际验证结果

| 检查项 | 实测结果 | 证据及边界 |
| --- | --- | --- |
| 后端编译 | 通过，退出码 0 | 使用 IDEA 内置 Maven 3.9.16、现有本地依赖缓存；未重启后端 |
| 后端全量测试 | 186 项，失败 0，错误 0，跳过 0 | `target/surefire-reports/TEST-*.xml`；最终一次显式启用 MySQL 专项测试 |
| 真实 MySQL 专项测试 | 9 项通过，无跳过 | `SafetyMySqlIntegrationTest` 实际执行 V1/V2、29 实体验证、旧库接管、唯一约束和库存并发测试 |
| 额外库存流水日期测试 | 1 项通过 | 工作区现有未跟踪的 `StoreInventoryLedgerRepositoryTest`；因此总数比历史提交记录的 185 多 1 |
| 测试库清理 | 完成 | 测试后查询 `safety_it_%` schema 数量为 0；未迁移现有 `paismart` 库 |
| 前端类型检查 | 通过，退出码 0 | `pnpm.cmd typecheck` |
| 扫描器自检 | 通过 | `node scripts/check-no-browser-secrets.mjs --self-test` |
| Vite 真实代理验收 | 通过 | 拒绝 13 种 OCR 路径；正常 API 通过，正常 WebSocket 返回 101 |
| 安全文件定向 lint | 通过，无输出，退出码 0 | 扫描脚本、代理验收脚本及 `build/config/proxy.ts`；不代表全仓 lint 已重跑 |
| 当前差异空白检查 | 通过 | `git diff --check` |
| Nginx 实际代理验收 | 本轮未执行 | 当前未发现可直接调用的 `nginx`；历史提交中的结果不作为本轮新鲜证据 |
| 浏览器业务流程 | 本轮未完成 | 本机 9527、8081 均无监听，未取得真实业务页面请求/响应 |

本轮环境为 Java 26.0.1、MySQL 9.7.0，与历史提交及 CI 的 Java 17、MySQL 8.0.44 不同。本轮通过结果不能替代这两个版本的 CI 验证。

## 工作区安全扫描的特殊状态

直接运行 `security:check` 时，已删除但仍在真实 Git 索引中的 `SmartPAI.iml` 被严格读取检查报告为 `read-error`；该报告并不是新密钥命中。

本轮复制真实索引为临时索引，仅在临时索引中反映此删除后运行同一个扫描脚本，结果通过。临时索引随后删除，用户真实索引未改变。**正常工作区的 `security:check` 仍会被这项待暂存删除阻断。** 后续处理该 IDE 文件删除并暂存后，应直接重跑标准扫描命令。

## 当前运行与业务库状态

- 本机没有运行中的 Java 后端，9527 和 8081 均未监听；不能确认运行中的应用加载了最新代码。
- MySQL 在 3306 监听，现有业务库为 `paismart`。
- `paismart` 内没有 `flyway_schema_history`。
- `store_inventory_ledger` 没有 `source_item_id`；唯一索引查询只返回主键 `PRIMARY(id)`，缺少 `uk_store_inventory_ledger_operation_source_item`。
- 商品、库存、库存流水、销售账单四张表的行数均为 0。此结果不能推断其他业务表为空。
- 配置默认 `baseline-on-migrate=false`。业务库已有表且没有版本记录，启动迁移需要先按已有数据库接管流程完成结构核对，不能直接当作新空库处理。

## 本轮收尾动作

1. 定位并使用本机已有 Maven，完成编译及自动化验证，没有修改全局 PATH 或重启后端。
2. 为本地已缓存的 `prettier-plugin-jsdoc`、`prettier-plugin-json-sort` 恢复缺失的 `node_modules` 目录链接，解决 lint 的依赖读取错误；未下载依赖或修改锁文件。
3. 完成真实 MySQL 临时 schema 测试并核对清理结果。
4. 保存本记录；测试日志位于 `.codex-tmp/closure-backend-tests.log`、`.codex-tmp/closure-backend-mysql-tests.log`，测试明细位于 `target/surefire-reports/`。
5. 保留原有代码、配置、IDE 文件、测试、文档及输出文件的未提交状态；本轮未提交或推送。

## 完整验收的剩余步骤

- [ ] 按 [Flyway 数据库迁移指南](../databases/flyway-migration-guide.md) 审计旧库、备份并在副本演练接管，然后完成目标业务库 V2 迁移及 Hibernate 校验。
- [ ] 启动前后端，确认实际连接的数据库及最新代码加载状态；在真实浏览器复测相关业务流程，核对网络返回与库存流水数据。
- [ ] 在具备 Nginx 的环境重跑 `scripts/verify-nginx-ocr.mjs`，补齐本轮部署代理证据。
- [ ] 处理 `SmartPAI.iml` 待暂存删除，直接重跑标准 `security:check`。
- [ ] 获取 Java 17、MySQL 8.0.44 环境的当前 CI 结果，再认定与历史目标环境一致的验收完成。

这些事项仍未闭环，因此本轮状态为**代码验证通过，运行态验收待完成**。
