# Flyway 数据库迁移指南

## 适用范围

PaiSmart 从 `V1__baseline_schema.sql` 开始由 Flyway 管理 MySQL 结构版本。该基线以当前 29 个生产 JPA 实体为准；`docs/databases/ddl.sql` 仅保留为历史参考，不是迁移来源，也不得被运行时执行。

测试配置中的 H2 继续使用 `ddl-auto=create-drop` 且关闭 Flyway。H2 单元测试只能证明 Java 逻辑，不构成 MySQL DDL、Flyway 历史或生产迁移可用性的证据。

## 环境变量

运行迁移至少需要配置以下环境变量：

| 环境变量 | 含义 | 推荐值或约束 |
| --- | --- | --- |
| `SPRING_DATASOURCE_URL` | 目标 MySQL JDBC URL | 必须明确目标库，生产执行前复核主机、端口和库名 |
| `SPRING_DATASOURCE_USERNAME` | 数据库账号 | 使用具备所需 DDL 权限的专用账号 |
| `SPRING_DATASOURCE_PASSWORD` | 数据库密码 | 仅通过密钥管理或运行环境注入，禁止提交到仓库 |
| `SPRING_FLYWAY_ENABLED` | 是否启用 Flyway | 默认 `true` |
| `SPRING_FLYWAY_BASELINE_ON_MIGRATE` | 非空旧库是否自动建立基线记录 | 默认 `false`；仅在旧库结构审计和副本演练通过后显式设为 `true` |
| `SPRING_FLYWAY_BASELINE_VERSION` | 旧库基线版本 | 固定为 `1` |
| `SPRING_FLYWAY_VALIDATE_MIGRATION_NAMING` | 是否严格校验迁移命名 | 默认 `true` |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | Hibernate 结构策略 | 非 dev 环境保持 `validate`；本地 dev 可显式使用 `update` |

## 已有非空数据库建立基线

`baseline-on-migrate=true` 的含义是：当目标 schema 已有业务表但尚无 `flyway_schema_history` 时，Flyway 会写入版本 `1` 的基线记录，并跳过 V1 的建表语句。它不会证明旧库结构已经与 V1 一致。

首次接管已有数据库时必须按以下边界执行：

1. 停止写流量，并完成可恢复的全库备份或存储快照。
2. 核对 JDBC URL、当前数据库名、MySQL 版本和账号权限，禁止在未确认目标时运行。
3. 将现有表、列、索引、唯一约束和外键与 V1 逐项比对；存在差异时先编写新的前向迁移，不得伪造一致性。
4. 在生产数据副本或预发布环境运行一次应用启动迁移，并确认 Flyway 基线记录和 Hibernate `ddl-auto=validate` 均成功。
5. 只有同一构建在预发布完成运行时验证后，才允许在生产窗口执行。

## 全新数据库

目标 schema 为空时，Flyway 依次执行 V1 至 V4 并记录到 `flyway_schema_history`。V1 创建 29 张业务表，V2 增加库存流水幂等约束，V3 为文档向量增加联合索引，V4 回填历史向量化状态，空库没有待回填数据。应用随后由 Hibernate `ddl-auto=validate` 校验实体映射，任何缺表、缺列或类型不兼容都必须阻止启动。

全新环境不得先用 Hibernate `update` 造表再补 Flyway 历史，否则无法证明迁移链可以独立重建当前结构。

## 从 V2 升级到 V3

`V3__document_vectors_file_user_chunk_index.sql` 仅新增普通非唯一索引，支持按文件和用户计数、按分块序号读取原文。同一用户的重复分块、不同用户上传同一文件产生的分块均保留。从 V2 升到 V3 时只执行 V3，保持原有版本和校验和。

迁移前后都要在已确认的目标库核对索引。

```sql
SELECT index_name, seq_in_index, column_name, sub_part, non_unique, index_type, is_visible
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'document_vectors'
ORDER BY index_name, seq_in_index;
```

V2 的 `document_vectors` 只有主键索引。若已有同名索引或其他索引以相同三列开头，先暂停升级并核实结构差异，避免同名冲突或重复维护索引。升级后应见 `idx_document_vectors_file_user_chunk` 按 `file_md5`、`user_id`、`chunk_id` 排列，三列均为 `sub_part IS NULL`、`non_unique=1`，索引类型为可见的 `BTREE`。

建索引要扫描存量记录并占用临时空间和持久磁盘，长事务可能延长元数据锁等待。上线前在接近实际数据量的副本上测量耗时、磁盘余量和新增分块的写入开销，安排低峰窗口。上线后复核索引、查询计划和写入延迟。

## 从 V3 升级到 V4

`V4__backfill_legacy_vectorization_status.sql` 只处理上传已完成且向量化状态为 SQL NULL 的记录。每条记录按下表从上到下匹配首个条件。两种用量字段的值为零时也算有记录。

| 证据 | 写入的向量化状态 | 错误信息 |
| --- | --- | --- |
| 实际 Tokens 或实际切片数任一非空 | `COMPLETED` | 清空 |
| 相同 `file_md5` 和 `user_id` 至少有一条切片 | `COMPLETED` | 历史数据未统计实际 Tokens，可按需重试以回写实际向量化结果 |
| 估算 Tokens 或估算切片数任一非空 | `FAILED` | 历史向量化结果缺失，可点击重试向量化重新处理 |
| 无以上证据 | 保持 NULL | 保留原值 |

上传中、合并中、未知上传状态和已有向量化状态（包括空字符串）的行均保持原样。V4 只写 `vectorization_status` 和 `vectorization_error_message`，保留原用量、创建时间和合并时间，不调用模型、不扣费、不重建索引。切片存在沿用旧列表的判断规则，不能证明 Elasticsearch 中的索引完整。

### 发布窗口

1. 先在数据副本上核对两表均为 InnoDB，确认 V3 索引已就绪，并使用 `EXPLAIN` 核对 V4 的查询计划。单条更新可能扫描上传表并持锁，需在接近真实规模的副本上评估耗时、锁等待、事务日志空间和复制延迟。
2. 停止上传和重试入口，核对并排空待处理的文件任务，确认没有仍在处理的旧任务。消费者会跳过 `COMPLETED`，已有切片的未完成任务需在升级前处理完毕。停止旧实例、消费者和其他写入方，旧版列表读取也会写库。完成可恢复备份，保存下方查询的迁移前结果。
3. 使用启用 Flyway 的单个新版本实例执行升级。已在 V3 的库只新增 V4，原有版本及校验和应保持不变。未执行 V4 时不得先切换到新列表，避免漏掉历史回填。不要让旧版与新版同时写入。
4. 复查迁移结果后再恢复写流量。新版列表只读取已保存的状态。后续若从旧备份导入数据或发现遗漏，应单独审核并安排前向修复，Flyway 重启时不会重放 V4。

内置导入在 Flyway 之后执行。`vectorize` 遇到空切片会失败，只有成功返回后，才会在保存上传记录时把空状态设为 `COMPLETED`。实际 Tokens 或实际切片数任一非空时清除错误信息，否则保留上表的未统计用量提示。已有状态和用量保持原样，不追加切片查询或模型调用。

### 回填核对

在同一停写窗口内，升级前后分别运行以下查询。迁移前三类可回填行数之和应等于实际回填数，迁移后仅允许剩余无证据的行。对照备份按主键抽查状态、提示、原用量及时间，并确认其他用户的同摘要切片没有被借用。

```sql
SELECT CASE
         WHEN f.actual_embedding_tokens IS NOT NULL OR f.actual_chunk_count IS NOT NULL THEN 'actual'
         WHEN EXISTS (SELECT 1 FROM document_vectors v
                      WHERE v.file_md5 = f.file_md5 AND v.user_id = f.user_id) THEN 'chunks'
         WHEN f.estimated_embedding_tokens IS NOT NULL OR f.estimated_chunk_count IS NOT NULL THEN 'estimated'
         ELSE 'unknown'
       END AS evidence, COUNT(*) AS rows_in_group
FROM file_upload f
WHERE f.status = 1 AND f.vectorization_status IS NULL
GROUP BY evidence;
```

V4 在 InnoDB 上用单条更新完成回填。语句失败时应核对业务行是否保持原样，并检查 Flyway 是否记录了失败版本。若业务更新已提交但历史写入失败，也需先核对实际状态和备份，禁止直接改历史表或盲目重试。

## 生产备份与回滚边界

Flyway 迁移按前向版本执行，本项目不把自动 `undo` 当作生产回滚方案。生产发布前必须明确：

- 备份或快照的创建时间、校验结果、保留位置和恢复负责人；
- 应用停止写入的时间窗口；
- 迁移失败时先停止新版本应用，再按数据库平台流程恢复快照或执行经审核的补偿迁移；
- 数据恢复会覆盖备份时间点之后的写入，业务负责人必须接受该数据边界。

禁止在故障现场临时修改已经发布的迁移文件。若迁移已在任何共享环境执行，后续修正必须新增更高版本的前向迁移。修改旧文件会造成 checksum 不一致并破坏审计链。

## 验证 SQL

连接目标库后先确认当前 schema，再执行：

```sql
SELECT DATABASE() AS current_schema;

SELECT COUNT(*) AS business_table_count
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_type = 'BASE TABLE'
  AND table_name <> 'flyway_schema_history';

SELECT table_name
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_type = 'BASE TABLE'
ORDER BY table_name;

SELECT installed_rank, version, description, type, script, checksum, installed_on, success
FROM flyway_schema_history
ORDER BY installed_rank;
```

全新数据库的预期结果是 29 张业务表加 `flyway_schema_history`，成功的版本记录为 `1`、`2`、`3`、`4`。已有非空数据库在显式接管后，版本 `1` 类型显示为 `BASELINE`，随后执行 V2 至 V4。仍需保留结构比对证据。V2 添加可空 `source_item_id` 及来源/明细唯一键，历史多条 NULL 流水仍可共存。

## 自动化验证

`SafetyMySqlIntegrationTest` 会创建带随机名称的独立 schema，实际执行 Flyway，使用 Hibernate `validate` 校验全部 29 个生产实体，并发调用库存确认服务，并验证 V4 的回填优先级、跨用户隔离、重放、行锁等待和失败回滚。测试结束仅清理自己创建的 schema。禁止把 H2 测试或 SQL 文本检查当作此验证的替代。

使用独立 MySQL 实例（例如本地端口 13308）创建一个名为 `safety_integration` 的测试入口库后运行：

```bash
mvn -q -Dsafety.mysql.url=jdbc:mysql://127.0.0.1:13308/safety_integration test
```

如测试实例需要认证，通过 `safety.mysql.user`、`safety.mysql.password` 注入测试专用凭据。账号需要创建/删除临时 schema 及查询 `performance_schema` 锁等待的权限；不要使用生产连接。CI 使用 MySQL 8.0.44 服务并明确提供 URL；普通本地测试未提供 URL 时会显式跳过 MySQL 用例。

最后必须使用与发布相同的应用构建、配置和数据库连接启动一次，并在日志中确认 Flyway 完成且 Hibernate `ddl-auto=validate` 上下文成功。没有这一步运行时迁移验证，不得进入生产发布。
