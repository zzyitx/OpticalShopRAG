import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

// 每个场景使用独立进程运行 CLI，替换网络传输，保留脚本的实际参数解析、断言和退出码。
function simulate() {
  let sockets = 0;
  let reads = 0;
  const scenario = process.env.TEST_SCENARIO;
  globalThis.fetch = async url => {
    const data = url.endsWith('/login')
      ? { token: 'fixture' }
      : {
          generationId: 'A',
          content: ['ab', 'abc', 'abcd'][reads++],
          status: reads === 3 ? 'COMPLETED' : 'STREAMING'
        };
    return Response.json({ code: 200, data });
  };
  globalThis.WebSocket = class extends EventTarget {
    static CLOSED = 3;
    readyState = 1;
    constructor() {
      super();
      const first = ++sockets === 1;
      queueMicrotask(() => {
        this.dispatchEvent(new Event('open'));
        this.frame({ type: 'connection' });
        if (!first) {
          const generationId = scenario === 'wrong' ? 'B' : 'A';
          this.frame({ type: 'chunk', generationId, chunk: 'd' });
          this.frame({ type: 'completion', generationId, status: 'finished' });
        }
      });
    }
    frame(payload) {
      this.dispatchEvent(new MessageEvent('message', { data: JSON.stringify(payload) }));
    }
    send() {
      this.frame({ type: 'start', generationId: 'A', conversationId: 'session' });
      if (scenario === 'silent') return;
      this.frame({ type: 'chunk', generationId: 'A', chunk: 'a' });
    }
    close(code, reason) {
      this.readyState = 3;
      this.dispatchEvent(Object.assign(new Event('close'), { code, reason }));
    }
  };
}

function run(scenario) {
  const preload = 'data:text/javascript,' + encodeURIComponent(`(${simulate.toString()})();`);
  return spawnSync(process.execPath, [
    '--import', preload, fileURLToPath(new URL('./chat-reconnect-smoke-test.mjs', import.meta.url)),
    '--password', 'fixture', '--timeout-ms', '150', '--disconnect-after-chunks', '1',
    '--disconnect-delay-ms', '0', '--active-check-delay-ms', '0', '--reconnect-delay-ms', '0',
    '--settle-after-completion-ms', '0'
  ], { encoding: 'utf8', timeout: 5000, env: { ...process.env, TEST_SCENARIO: scenario } });
}

test('同一任务的分片、完成帧及最终快照能够通过', () => {
  const result = run('valid');
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /summary/);
});

test('另一个任务的分片和完成帧不能使重连检查成功', () => {
  const result = run('wrong');
  assert.equal(result.status, 1);
  assert.doesNotMatch(result.stdout, /summary/);
});

test('主连接未收到足够分片时在截止时间内失败', () => {
  const result = run('silent');
  assert.equal(result.status, 1);
  assert.match(result.stderr, /timeout.*ws1/);
});
