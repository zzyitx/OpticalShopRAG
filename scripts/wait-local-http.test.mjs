import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const cli = fileURLToPath(new URL('./wait-local-http.mjs', import.meta.url));
const frontend = readFileSync(new URL('../frontend/index.html', import.meta.url));
const backend = readFileSync(new URL('../src/main/resources/static/test.html', import.meta.url));

async function serve(t, handler) {
  const server = createServer(handler);
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => server.close());
  return String(server.address().port);
}

function run(...args) {
  return promisify(execFile)(process.execPath, [cli, ...args], { timeout: 5000, windowsHide: true });
}

test('前端只请求根路径，服务暂未就绪或页面不匹配时继续等待', async t => {
  const requests = [];
  const port = await serve(t, (req, res) => {
    requests.push([req.method, req.url]);
    if (requests.length === 1) res.writeHead(503).end(frontend);
    else if (requests.length === 2) res.end(backend);
    else if (requests.length === 3) res.end(frontend.toString().replace('main.ts', 'main.tsx'));
    else if (requests.length === 4) res.end('<script src="/src/main.ts"></script>');
    else res.end(frontend.toString().replace('main.ts', 'main.ts?t=123'));
  });
  await run('frontend', '--port', port);
  assert.deepEqual(requests, Array(5).fill(['GET', '/']));
});

test('意外的协议切换仍按 HTTP 未就绪处理', async t => {
  const port = await serve(t, (_, res) => {
    res.writeHead(101, { Connection: 'Upgrade', Upgrade: 'websocket' }).end();
  });
  await assert.rejects(run('frontend', '--port', port, '--timeout-ms', '400'), { code: 1 });
});

test('后端直连公开静态页面，无需登录或代理', async t => {
  let proxied = false;
  const proxy = await serve(t, (_, res) => {
    proxied = true;
    res.writeHead(403).end();
  });
  const port = await serve(t, (req, res) => {
    assert.equal(req.method, 'GET');
    assert.equal(req.url, '/test.html');
    assert.equal(req.headers.authorization, undefined);
    res.end(backend);
  });
  const url = `http://127.0.0.1:${proxy}`;
  await promisify(execFile)(process.execPath, [cli, 'backend', '--port', port], {
    timeout: 5000, windowsHide: true,
    env: { ...process.env, NODE_USE_ENV_PROXY: '1', HTTP_PROXY: url, http_proxy: url, NO_PROXY: '', no_proxy: '' }
  });
  assert.equal(proxied, false);
});

test('不跟随重定向，不回显响应内容或目标', async t => {
  const paths = new Set();
  const port = await serve(t, (req, res) => {
    paths.add(req.url);
    if (req.url === '/') res.writeHead(302, { location: '/private' }).end('confidential');
    else res.end(frontend);
  });
  await assert.rejects(run('frontend', '--port', port, '--timeout-ms', '400'), error => {
    assert.equal(error.code, 1);
    assert.doesNotMatch(error.stderr + error.stdout, /private|confidential/);
    return true;
  });
  assert.deepEqual([...paths], ['/']);
});

test('接收响应时卡住也不能突破总超时', async t => {
  let requested = false;
  const port = await serve(t, (_, res) => {
    requested = true;
    res.write('incomplete');
  });
  await assert.rejects(run('backend', '--port', port, '--timeout-ms', '300'), { code: 1 });
  assert.equal(requested, true);
});

test('拒绝任意地址、非法端口和无界等待', async () => {
  for (const args of [['http://example.invalid'], ['backend', '--port', '65536'], ['frontend', '--timeout-ms', '0']]) {
    await assert.rejects(run(...args), { code: 2 });
  }
});
