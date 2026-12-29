# 本地类型检查

在 `frontend` 目录安装依赖后，新工作树先运行一次 `pnpm build:test`，生成自动导入和组件的类型声明。新增或移除自动导入、组件后，请确认 Vite 已更新这些声明。

反复修改代码时运行 `pnpm typecheck:incremental`。首次运行会写入 `.cache/vue-tsc.tsbuildinfo`，后续检查复用未变化文件的结果。多个 Agent 并行时各用独立的 Git 工作树，避免同时写入同一份缓存。

升级依赖或遇到可疑诊断时，删除该缓存文件后重试。提交前可用 `pnpm typecheck` 做全量核对，CI 继续执行全量检查。
