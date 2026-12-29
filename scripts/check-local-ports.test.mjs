import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { createServer } from 'node:net';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const cli = fileURLToPath(new URL('./check-local-ports.mjs', import.meta.url));
function run(...ports) {
  return spawnSync(process.execPath, [cli, ...ports.map(String)], { encoding: 'utf8', timeout: 5000 });
}

async function listen(host) {
  const server = createServer(socket => socket.destroy());
  server.listen(0, host);
  await once(server, 'listening');
  return server;
}

test('仅单个地址族监听时也能确认 TCP 连通', async t => {
  for (const host of ['127.0.0.1', '::1']) {
    await t.test(host, async t => {
      let server;
      try {
        server = await listen(host);
      } catch (error) {
        if (host === '::1' && ['EAFNOSUPPORT', 'EADDRNOTAVAIL'].includes(error.code)) return t.skip(error.code);
        throw error;
      }
      t.after(() => server.close());
      const result = run(server.address().port);
      assert.equal(result.status, 0, result.stderr);
      assert.ok(result.stdout.includes(host + '=OPEN'));
    });
  }
});

test('部分端口不通时按输入顺序返回原因并失败', async t => {
  const open = await listen('127.0.0.1');
  t.after(() => open.close());
  const closed = await listen('127.0.0.1');
  const port = closed.address().port;
  await new Promise(resolve => closed.close(resolve));
  const result = run(port, open.address().port);
  const lines = result.stdout.trim().split('\n');
  assert.equal(result.status, 1);
  assert.equal(lines.length, 2);
  assert.ok(lines[0].startsWith(port + ' '));
  assert.match(lines[0], /127\.0\.0\.1=(ECONNREFUSED|ETIMEDOUT)/);
  assert.ok(lines[1].startsWith(open.address().port + ' 127.0.0.1=OPEN'));
});

test('只接收最多八个本机端口号，非法输入不发起部分检查', () => {
  for (const args of [[8081, 'example.org'], [0], [65536], ['1e3'], Array.from({ length: 9 }, (_, i) => i + 1)]) {
    const result = run(...args);
    assert.equal(result.status, 2, result.stderr);
    assert.equal(result.stdout, '');
  }
});
