# 聊天断线重连验收

## 隔离回归

使用仓库 CI 所用的 Node.js 22，在项目根目录执行以下命令。

```bash
node --test scripts/chat-reconnect-smoke.test.mjs
```

三条用例用模拟 WebSocket 和 HTTP 响应分别验证正常恢复、收到其他任务的完成帧、主连接一直没有足够分片。它们不会登录服务器或调用模型。

## 真实服务验收

该步骤会登录测试账号、发送真实问题，可能产生模型费用和持久化的聊天记录。请使用有聊天权限和足够额度的专用账号。通过当前进程的环境变量 `PAI_SMOKE_PASSWORD` 提供密码，避免把密码写入脚本或命令历史。脚本保留 `--password` 参数兼容既有调用。

```bash
node scripts/chat-reconnect-smoke-test.mjs --username test-user
```

默认访问本机 8081 端口，HTTP 根路径为 `/api/v1`，WebSocket 根路径为 `/chat`。可通过 `--api-base` 和 `--ws-base` 一起指定同一套可信服务。默认用户名为 `admin`，没有内置密码。

| 参数 | 默认值 | 作用 |
| --- | --- | --- |
| `--prompt` | 知识库与 RAG 工作流介绍 | 选择足够长的回答，确保断线时仍在生成 |
| `--disconnect-after-chunks` | 10 | 收到指定任务的分片数后安排断开 |
| `--disconnect-delay-ms` | 50 | 达到分片数后延迟断开的毫秒数 |
| `--active-check-delay-ms` | 800 | 断开后等待多久再查活动任务，单位为毫秒 |
| `--reconnect-delay-ms` | 1200 | 再次取快照并重连前等待的毫秒数 |
| `--settle-after-completion-ms` | 500 | 收到完成帧后读取最终快照前等待的毫秒数 |
| `--timeout-ms` | 30000 | 每次 HTTP 请求和每条连接等待目标事件的时限，单位为毫秒 |

脚本按 `generationId` 核对两次连接和快照。成功时应看到 `login-ok`、`ws1-start`、`ws1-closed`、`active-after-disconnect`、`snapshot-before-reconnect`、`ws2-completed` 和 `summary`。断开期间正文继续增加，重连后收到同一任务的新分片和完成帧，最终快照为 `COMPLETED` 且与重连内容相符。校验失败返回退出码 1。若回答过短，调低断开分片数或延长问题。
