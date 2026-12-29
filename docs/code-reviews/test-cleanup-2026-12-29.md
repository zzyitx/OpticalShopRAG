# 测试清理与回归证据（2026-12-29 UTC）

基线为 `d16a94b2`，改动为 `0d1c35a0`。按 Surefire 报告、Playwright 实际展开结果和脚本入口核对了 57 个 Java 测试类、4 份浏览器规范和 9 份脚本。三组审查分别覆盖基础设施与根脚本、A–P 服务、Q–Z 服务与前端。以下按方法记录已证实的好测试，再按类或脚本列出处置。同组未单列变动的方法均保留。

## 近 30 天的好测试

取 2026-11-29 15:43:30 至 2026-12-29 15:43:30 UTC。GitHub 上核对了 PR #1–11 的说明、讨论、审批、行评和 Actions 作业。11 个 PR 各一次通过，讨论与审阅记录为空。25 次工作流中 22 成功、3 取消、0 失败，均为第一次尝试。#1–6 的分支推送与 PR 测了同一提交，不宜视为独立重试。连续合并时取消了主分支的 52553506403、52553570744、52553604057。其中两次汇总检查按设计拒绝通过，一次未分配作业。

本地按仓库和时间筛查 76 份候选会话记录，54 份元数据匹配，22 份按路径进一步筛选。13 份会话中的 69 条候选输出含转录和重复，另交叉核对项目验收记录、红绿日志与提交。以下仅将能定位到方法及失败原因的实例标为好测试。日期均为 UTC。开发中专为复现缺陷而新增的红灯单列，不能当成线上事故或历史 CI 拦截次数。

| 日期 | 好测试 | 失败事实与修复 |
| --- | --- | --- |
| 12-29 | `BootstrapKnowledgeInitializerTest.doesNotOverwriteAnotherPrivateUploadWithTheSameDigest` | 集成时全量 300 项中此项失败。按摘要及上传人定位后通过，见 `437148ff`。 |
| 12-01 | `LlmProviderRouterRequestTest.streamingCoalescesTextAndKeepsBlockingCallbacksOffNetworkThreads` | 本地 HTTP 流的 100 片段触发 100 次回调，合批后通过。 |
| 12-01 至 02 | `StoreInventoryControllerTest.duplicateInboundConfirmationReturnsConflictWithBusinessCode` | 现场重复确认返回空 500，新测试复现。修复后返回 409 和业务码，库存与流水不变，见 `3419fc0d`。 |
| 12-01 至 02 | `ChatKnowledgeCitationTest.multipleSearchesKeepModelLabelsAndPreviewEvidenceInSync` | 现场引用错配，新测试复现多次检索的编号与出处偏移。修复后复核正文与预览，见 `07bec2ac`。 |
| 12-12 | `UsageBalanceSnapshotTest.snapshotsCountSettledRequestsAcrossDaysEvenAfterRedisMigration` | 排除配置污染后，跨日结算请求期望 13、实得 0。改从结算流水恢复，见 `17854328`。 |

12-29 审计后的刻意复现也作为好测试保留，见 [整改记录](slop-remediation-2026-12-29.md) 和 `437148ff`。以下方法在本地红灯记录中有名可查。

- `AuthorizationIntegrityTest` 的 `repeatedAuthorizationPreservesExactlyOneAssignmentAndExplicitDenials`、`replacingAnUnchangedRolePermissionDoesNotViolateItsUniqueKey`、`editingAnInviteLocksTheSameRowAsRedemptionUntilCommit`。
- `ConversationIsolationTest` 的 `onlyOwnerCanAccessSessionMessagesAndReferences`、`dateRangeIsAppliedToTheSelectedConversation`、`switchAndArchiveRejectOtherOwnersBeforeChangingState`、`stalePointerCannotWriteToAnotherOwnersSession`、`archivedSessionCannotBecomeTheActiveWritingTarget`。
- `ChatSocketAccessTest.revokedPermissionBlocksAnAlreadyConnectedUser`。

本地另见断线检查取样过早、文本归属误判、开发配置污染、离线依赖缺失和 MySQL 锁等待监控不可用。历史输出缺完整运行分母，无法计算本地历史无故失败率。测试仅在十轮中通过，不能证明它永远不会失败。无断言、重复且有替代覆盖、仅演示框架机制或断言已移除夹具，才据此删减。

## Java 用例逐类处置

前后计数按 JUnit 实际执行次数，包括参数化展开。总数从 319 变为 311，9 项隔离 MySQL 测试全部保留。

| 测试类或入口 | 前 → 后 | 结论 | 依据 |
| --- | ---: | --- | --- |
| `AgentToolRegistryTest` | 12 → 12 | 保留 | 逐个经营工具验证对应读权限及无有效身份时拒绝执行，并核对库存查询参数和结果元数据。 |
| `AliyunOcrServiceSecurityTest` | 4 → 4 | 保留 | OCR 开关、缺失配置时拒绝启动和回调身份校验分别覆盖部署与请求边界。 |
| `AuthenticationBoundaryTest` | 4 → 4 | 保留 | 校验创作者响应字段最小化、账号删除后返回 401 且不续签、下游和基础设施故障不冒充成功。 |
| `AuthorizationIntegrityTest` | 7 → 7 | 保留 | 验证 JPA 唯一约束下授权重复提交、组织引用、角色保留及邀请编辑锁。 |
| `BootstrapKnowledgeInitializerTest` | 5 → 5 | 保留 | 保护知识库初始化不删除同名人工上传、不覆盖其他上传人同摘要文档，并覆盖缺失、已完成和重复引导记录。 |
| `ChatKnowledgeCitationTest` | 1 → 1 | 保留 | 连续多次检索时核对模型所见编号、文件、页码与保存的证据映射。 |
| `ChatSocketAccessTest` | 4 → 4 | 保留 | 限制未授权或已撤权 WebSocket 用户，停止指令异常时也不能被当作付费问题。 |
| `ConversationIsolationTest` | 6 → 6 | 保留 | 用真实 JPA 行验证会话读取、写入、切换、日期筛选及归档边界与用户归属一致。 |
| `ConversationServiceTest` | 2 → 2 | 保留 | 无会话 ID 的旧保存入口仍存在，历史查询仍有控制器调用。 |
| `DailyQuotaReadsTest` | 3 → 3 | 保留 | 保护 Redis 批量读取、缺失计数、停用范围、账号过滤及 501 人分批边界。 |
| `DeepSeekClientTest` | 5 → 5 | 保留 | 以本地 HTTP 验证预算耗尽时不出网、额度预占和结算、异常响应向调用方传播、结束时中断只结算一次。 |
| `DocumentOwnershipTest` | 13 → 13 | 保留 | 同摘要多上传者的删除、下载、索引、导入与任务重投必须维持独立归属和状态。 |
| `FlywayBaselineCoverageTest` | 9 → 9 | 精简 | 删除两处点名 test_entity 的反向断言。实体和迁移仍各自与 29 张表的完整集合比对，保留列、注释、索引和误改样例。 |
| `HybridSearchVisibilityTest` | 7 → 7 | 保留 | 参数矩阵核对混合及回退请求使用同一可见性范围，并兼容历史公开字段。 |
| `InternalOcrAuthorizationManagerTest` | 5 → 5 | 保留 | 验证授权判断对连接地址分类并安全处理非法地址。 |
| `InternalOcrDisabledSecurityChainTest` | 3 → 3 | 保留 | 显式核对禁用 OCR 时健康响应、识别请求和远端拒绝边界。 |
| `InternalOcrSecurityChainTest` | 17 → 17 | 保留 | 使用生产认证过滤链确认 OCR 别名、回环访问、凭证拒绝及健康检查边界。 |
| `InviteCodeServiceTest` | 4 → 4 | 保留 | 涵盖邀请码实际计数递增、过期拒绝、管理员可建无有效期码及普通用户不可创建。 |
| `JwtUtilsRefreshTest` | 7 → 4 | 精简 | 合并新令牌声明与两个刷新判断。移除固定等待和重复续签，直接断言新旧会话 ID 不同、旧 ID 被拉黑。 |
| `KafkaConfigTest` | 2 → 2 | 保留 | 保护启动偏移与事务可见性配置，并避免多个应用实例产生相同的事务前缀。 |
| `LiteParseOcrAdapterServiceTest` | 2 → 2 | 保留 | 覆盖外部 OCR 块到 LiteParse 结果的文本、坐标和置信度转换及无块时的文本降级。 |
| `LlmProviderRouterRequestTest` | 4 → 4 | 保留 | 用本地 HTTP/SSE 验证模型请求契约、流式正文完整性、回调合批及线程位置。 |
| `LlmProviderRouterSettlementTest` | 5 → 5 | 保留 | 核对缺失供应商计数时本地估算、结算异常传播和并发停止只结算一次。 |
| `ModelProviderConfigServiceTest` | 6 → 6 | 保留 | 保护默认供应商加载、密钥密文持久化、嵌入切换拦截、空输入复用密钥及兼容地址规范化。 |
| `NginxSecurityContractTest` | 3 → 0 | 精简 | 去掉 Java 模拟 URI 归一及配置顺序匹配。拒绝和放行请求移到下表的真实 Nginx 探针，单跑 Maven 不再验证代理。 |
| `OrganizationVisibilityTest` | 4 → 4 | 保留 | 保护组织变更后预览使用现行权限、事务提交后失效缓存和撤销主组织的回退。 |
| `ParseServiceTest` | 6 → 0 | 精简 | 6 个分词用例的场景并入 ParseServiceUnitTest，移除重复反射和 Mockito 装配。 |
| `ParseServiceUnitTest` | 23 → 28 | 精简 | 两类合计 29 → 28。删除只打印的 `previewNormalizeLiteParseText_PageOneSample` 和单次 5 秒阈值。长文本保留重组校验，并检查最后一块和空块。 |
| `PermissionServiceTest` | 3 → 3 | 保留 | 保护管理员通配、普通用户拒绝优先，以及未迁移角色的历史 RAG 能力。 |
| `RateLimitConfigServiceTest` | 3 → 3 | 保留 | 限流覆盖值在加载、修改和拒绝非法日限额时保持配置一致。 |
| `RechargeCallbackSecurityTest` | 1 → 1 | 保留 | 只允许支付通知 POST 在无用户登录时到达验签，约束相近路径和其他方法。 |
| `RechargeSettlementTest` | 19 → 19 | 保留 | 防止重复发放充值权益、跨账户查询及失败交易污染订单或余额。 |
| `SafetyMySqlIntegrationTest` | 9 → 9 | 保留 | 在实际 MySQL 跑迁移、数据库约束、库存并发、幂等和跨 SKU 回滚。 |
| `SmartPaiApplicationTests` | 1 → 1 | 保留 | 使用完整 Spring Boot 上下文检查组件装配，覆盖单模块测试看不到的启动关系。 |
| `StartupConfigurationTest` | 4 → 4 | 保留 | 保护外部显式 profile 优先，并保证生产安全校验在管理员引导前执行。 |
| `StoreDashboardServiceTest` | 3 → 3 | 保留 | 保证闭区间统计、库存风险分桶、无金额旧账和查询次数。 |
| `StoreInventoryControllerTest` | 5 → 5 | 保留 | 重复确认通过 HTTP 409 和业务码报错，同时保护库存、单据和流水查询契约。 |
| `StoreInventoryLedgerRepositoryTest` | 1 → 1 | 保留 | 保持半开时间区间，次日零点流水不能混入前日报表。 |
| `StoreInventoryServiceTest` | 16 → 16 | 保留 | 保证库存确认、取消、锁顺序、流水来源与分页白名单，防止重复入账和负库存。 |
| `StoreInventoryStockRepositoryTest` | 2 → 2 | 保留 | 已有库存字段在建行时保持不变，同 SKU 并发初始化只生成一行并串行累加。 |
| `StoreOperatorResolverTest` | 3 → 3 | 保留 | 审计记录区分已认证操作者、匿名身份及缺失或未认证身份。 |
| `StoreOrderLockRepositoryTest` | 2 → 2 | 保留 | 分别验证入库单与出库单的仓储查询确实阻塞第二笔事务。 |
| `StoreProductServiceTest` | 2 → 2 | 保留 | 保护 SKU 唯一性产品创建成功路径和重复冲突的业务语义。 |
| `StoreQueryServiceTest` | 8 → 8 | 精简 | 仅姓名和空筛选按两行执行，均要求正确业务码且不触发账单查询。 |
| `StoreSalesBillCsvServiceTest` | 3 → 2 | 精简 | CSV 模板与导入共用一次生成结果，仍独立断言表头顺序并验证业务层收到两行，XLSX 单独验证。 |
| `StoreSalesBillServiceTest` | 5 → 5 | 保留 | 让同手机号能创建独立账单，保留旧账历史与修改审计，正确定义销售出库。 |
| `TokenCacheServiceTest` | 10 → 10 | 保留 | 防止注销黑名单被缓存恢复，保护 Redis 失败、远程校验与强制校验边界。 |
| `UploadControllerTest` | 5 → 5 | 保留 | 覆盖组织文件限额、管理员例外、虚报大小、失败重派发及已完成合并幂等。 |
| `UploadServiceTest` | 5 → 5 | 保留 | 防止已完成或合并中继续写分片，保护 MinIO、数据库与 Redis 命中和写入顺序。 |
| `UsageBalanceQuotaServiceTest` | 7 → 7 | 保留 | 防止关闭配额仍扣费，保护余额判定一致、批量快照与系统用户例外。 |
| `UsageBalanceSnapshotTest` | 1 → 1 | 保留 | 结算请求跨日聚合在 Redis 迁移后仍保留历史。 |
| `UsageDashboardQueriesTest` | 3 → 3 | 保留 | 防止榜单用户名查询退化、同分排序变化以及告警被榜单前五截断。 |
| `UsageDashboardServiceTest` | 2 → 2 | 保留 | 日配额看板在健康快照及快照缺失时均正常返回。 |
| `UsageQuotaServiceTest` | 2 → 2 | 保留 | 超限撤回预留量，结算按实际 Token 校正并计一次请求。 |
| `UserServiceTest` | 12 → 12 | 精简 | 非法和超全局上限采用两行参数，逐项查错误消息和未写入。 |
| `UserTokenServiceTest` | 7 → 7 | 保留 | 保护首赠幂等、读写权限、回滚和批量缓存效率。 |
| `WxPayServiceTest` | 2 → 2 | 保留 | 关闭支付通道时立即拒绝，验签输入保留原始换行及 UTF-8 字节。 |

## 浏览器与脚本

Playwright 按实际展开的用例计数。Node 两条命令按 TAP 结果合计 14 + 4，含两个地址族子测试。PowerShell、扫描器自测、Vite、Nginx 各按一项独立检查记录。

| 测试类或入口 | 前 → 后 | 结论 | 依据 |
| --- | ---: | --- | --- |
| `frontend/playwright-auth-session.spec.ts` | 9 → 9 | 保留 | 保护换号、注销及续签时的令牌隔离和当前会话重试次数。 |
| `frontend/playwright-chat-isolation.spec.ts` | 7 → 7 | 保留 | 覆盖会话切换与异步请求交错、流片段重复、持久化失败、输入法和限流反馈。 |
| `frontend/playwright-kb-column.spec.ts` | 5 → 5 | 保留 | 保护跨上传人同摘要操作、下载重试定向、分片恢复与退出时取消。 |
| `frontend/playwright-store-and-permissions.spec.ts` | 13 → 13 | 保留 | 防止授权串写、客户账单残留、重复销售出库与导入并发污染。 |
| `frontend/scripts/check-no-browser-secrets.mjs` | 脚本 | 保留 | 用不安全样例验证浏览器密钥扫描器会拒绝泄露。 |
| `frontend/scripts/cleanup.test.mjs` | 脚本 | 保留 | 防止 CLI 忽略清理目录、误清理默认目标和锁文件。 |
| `frontend/scripts/request-cancel.test.mjs` | 脚本 | 保留 | 保证并行请求可单独取消且已完成请求从取消表释放。 |
| `frontend/scripts/verify-ocr-proxy.mjs` | 脚本 | 保留 | 保护 Vite 代理内部 OCR 路径的 HTTP 和 Upgrade 边界，验证正常接口和聊天仍连通。 |
| `scripts/Read-SourceLines.test.ps1` | 脚本 | 保留 | 覆盖含空格和方括号的路径、编码、空行、范围截断、非法范围及工作区修改后重新读取。 |
| `scripts/chat-reconnect-smoke.test.mjs` | 脚本 | 保留 | 保护重连验收脚本的同任务结束、跨任务隔离和超时。 |
| `scripts/check-local-ports.test.mjs` | 脚本 | 保留 | 验证端口检查工具的单地址族连通、部分端口失败与输入校验。 |
| `scripts/verify-nginx-ocr.mjs` | 脚本 | 精简 | 合并 Java 侧路径样例，向实际代理发送 21 条拒绝和 5 条放行请求，另验 WebSocket 101。拒绝请求不得到达上游。 |
| `scripts/wait-local-http.test.mjs` | 脚本 | 保留 | 保护就绪工具固定请求范围、重试、总截止时间及脱敏。 |

## 辅助文件

- **删除**仅相互引用的事务代理演示 TestEntity、TestEntityRepository、TransactionTestController、TransactionTestService、TestResponse。它们没有自动化断言。真实库存事务的锁竞争、唯一约束与整单回滚继续由 MySQL 验证。
- **删除**版本库内过期的 Playwright 失败状态，后续 test-results 目录由工具在本地管理。
- **保留**共用的 InternalOcrSecurityChainTestSupport，启用和禁用场景分别运行真实过滤链。
- 未找到只重复编译期类型检查的独立测试。保留的类型断言涉及运行时 JSON、异常传播或路由契约。账号被删除后的鉴权和停用通道拒付都属于现行规则。
