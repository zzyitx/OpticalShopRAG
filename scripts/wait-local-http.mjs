import { get } from 'node:http';
import { setTimeout as sleep } from 'node:timers/promises';
import { parseArgs } from 'node:util';

const targets = {
  backend: { port: 8081, path: '/test.html', matches: html => html.includes('<title>SmartPAI API 测试页面</title>') },
  frontend: {
    port: 9527,
    path: '/',
    matches: html => html.includes('<html lang="zh-cmn-Hans">') && /src="\/src\/main\.ts(?:\?[^"]*)?"/.test(html)
  }
};

function options() {
  const { positionals, values } = parseArgs({
    allowPositionals: true,
    options: { port: { type: 'string' }, 'timeout-ms': { type: 'string', default: '30000' } }
  });
  const [name] = positionals;
  if (positionals.length !== 1 || !Object.hasOwn(targets, name)) return;
  const port = Number(values.port ?? targets[name].port);
  const timeout = Number(values['timeout-ms']);
  if (!Number.isInteger(port) || port < 1 || port > 65535) return;
  if (!Number.isInteger(timeout) || timeout < 1 || timeout > 2_147_483_647) return;
  return { ...targets[name], port, timeout, name };
}

function probe({ port, path, matches }, remaining) {
  // 直连回环地址，不跟随重定向。校验静态页特征，避免把占用同一端口的其他服务当成就绪。
  const signal = AbortSignal.timeout(Math.min(1500, Math.ceil(remaining)));
  return new Promise(resolve => {
    const request = get({ hostname: '127.0.0.1', port, path, agent: false, signal }, res => {
      if (res.statusCode !== 200) {
        res.destroy();
        return resolve(false);
      }
      let prefix = '';
      res.setEncoding('utf8');
      res.on('data', chunk => {
        if (prefix.length < 8192) prefix += chunk.slice(0, 8192 - prefix.length);
      });
      res.on('end', () => resolve(matches(prefix)));
      res.on('error', () => resolve(false));
    });
    request.on('error', () => resolve(false));
    request.on('upgrade', (_, socket) => {
      socket.destroy();
      resolve(false);
    });
  });
}

async function waitForHttp(target) {
  const deadline = performance.now() + target.timeout;
  for (;;) {
    const remaining = deadline - performance.now();
    if (remaining <= 0) return false;
    if (await probe(target, remaining)) return performance.now() <= deadline;
    await sleep(Math.min(250, Math.max(0, deadline - performance.now())));
  }
}

let target;
try {
  target = options();
} catch {
  // 参数可能包含敏感信息，只输出固定用法。
}
if (!target) {
  console.error('使用 node scripts/wait-local-http.mjs backend|frontend [--port 端口] [--timeout-ms 毫秒]');
  process.exitCode = 2;
} else if (await waitForHttp(target)) {
  console.log(`${target.name} HTTP 已就绪`);
} else {
  console.error(`${target.name} HTTP 等待超时（${target.timeout} ms）`);
  process.exitCode = 1;
}
