import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { createServer, request } from 'node:http';
import { createServer as createViteServer } from 'vite';
import { createViteProxy } from '../build/config/proxy.ts';

// 使用实际 Vite middleware 与代理配置，所有流量只发往本次测试创建的上游探针。
const forwarded = [];
const backend = createServer((req, res) => {
  forwarded.push(req.url);
  res.writeHead(200).end('isolated upstream');
});
backend.on('upgrade', (req, socket) => {
  forwarded.push(req.url);
  const accept = createHash('sha1')
    .update(`${req.headers['sec-websocket-key']}258EAFA5-E914-47DA-95CA-C5AB0DC85B11`)
    .digest('base64');
  socket.end(
    `HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`
  );
});
await new Promise(resolve => {
  backend.listen(0, '127.0.0.1', resolve);
});
const upstream = `127.0.0.1:${backend.address().port}`;
const proxy = createViteProxy(
  {
    VITE_HTTP_PROXY: 'Y',
    VITE_PROXY_LOG: 'N',
    VITE_SERVICE_BASE_URL: `http://${upstream}/api/v1`,
    VITE_OTHER_SERVICE_BASE_URL: JSON.stringify({ api: `http://${upstream}/api/v1`, ws: `ws://${upstream}` })
  },
  true
);
let vite;
try {
  vite = await createViteServer({
    configFile: false,
    logLevel: 'silent',
    server: { host: '127.0.0.1', port: 0, proxy },
    optimizeDeps: { noDiscovery: true, include: [] }
  });
  await vite.listen();
  const port = vite.httpServer.address().port;
  const blocked = [
    '/proxy-default/internal/ocr',
    '/proxy-default/internal/ocr/liteparse',
    '/proxy-api/internal/ocr/aliyun/health',
    '/proxy-api/internal;probe=1/ocr/liteparse',
    '/proxy-default/internal%3bprobe/%6fcr/liteparse',
    '/proxy-default/internal//ocr/liteparse',
    '/proxy-default/other/../internal/ocr/liteparse',
    '/proxy-ws/api/v1/internal/ocr/liteparse',
    '/proxy-ws/api/v1;probe=1/internal/ocr/liteparse',
    '/proxy-ws/api/v1/internal%3bprobe/ocr/liteparse',
    '/proxy-ws/chat/..;/api/v1/internal/ocr/liteparse',
    '/proxy-ws/chat/%2e%2e%3b/api/v1/internal/ocr/liteparse'
  ];
  const before = forwarded.length;
  await Promise.all(
    blocked.map(async uri => {
      assert.equal(await probe(port, uri), 404, `OCR request was proxied: ${uri}`);
    })
  );
  assert.equal(forwarded.length, before);
  assert.equal(await probe(port, '/proxy-ws/api/v1/internal/ocr/liteparse', true), 404);
  assert.equal(await probe(port, '/proxy-default/users/login'), 200);
  assert.equal(await probe(port, '/proxy-api/internal/ocr-tools/health'), 200);
  assert.equal(await probe(port, '/proxy-ws/chat/test-session', true), 101);
  // eslint-disable-next-line no-console
  console.log(`VITE_OCR=PASS blocked=${blocked.length + 1} normal_api=PASS websocket=101`);
} finally {
  await vite?.close();
  await new Promise(resolve => {
    backend.close(resolve);
  });
}

function probe(port, uri, upgrade = false) {
  return new Promise((resolve, reject) => {
    const req = request(
      {
        host: '127.0.0.1',
        port,
        path: uri,
        headers: upgrade
          ? {
              Connection: 'Upgrade',
              Upgrade: 'websocket',
              'Sec-WebSocket-Key': 'dGVzdC10ZXN0LXRlc3QtdA==',
              'Sec-WebSocket-Version': '13'
            }
          : {}
      },
      res => {
        res.resume();
        resolve(res.statusCode);
      }
    );
    req.on('upgrade', (res, socket) => {
      socket.destroy();
      resolve(res.statusCode);
    });
    req.on('error', reject);
    req.setTimeout(3000, () => req.destroy(new Error('proxy probe timed out')));
    req.end();
  });
}
