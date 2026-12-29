import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtemp, mkdir, readFile, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { setTimeout } from 'node:timers/promises';

// 运行仓库中的实际代理配置，后端使用隔离 HTTP/WS 探针，避免触发云 OCR 或已有业务服务。
const binary = process.env.NGINX_BINARY || 'nginx';
const prefix = (await mkdtemp(path.join(tmpdir(), 'paismart-nginx-'))).replaceAll('\\', '/') + '/';
await mkdir(path.join(prefix, 'logs'));
await mkdir(path.join(prefix, 'temp'));
const forwarded = [];
const backend = createServer((req, res) => {
  forwarded.push(req.url);
  res.writeHead(200).end('isolated upstream');
});
backend.on('upgrade', (req, socket) => {
  forwarded.push(req.url);
  const accept = createHash('sha1').update(req.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  socket.end(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
});
await new Promise(resolve => backend.listen(0, '127.0.0.1', resolve));
const backendPort = backend.address().port;
const reservation = createServer();
await new Promise(resolve => reservation.listen(0, '127.0.0.1', resolve));
const proxyPort = reservation.address().port;
await new Promise(resolve => reservation.close(resolve));
let nginx;
try {
  const server = (await readFile(new URL('../docs/nginx.conf', import.meta.url), 'utf8'))
    .replace('listen 8080;', `listen 127.0.0.1:${proxyPort};`)
    .replaceAll('127.0.0.1:8081', `127.0.0.1:${backendPort}`);
  await writeFile(path.join(prefix, 'nginx.conf'), `pid logs/nginx.pid;\nerror_log logs/error.log;\nevents {}\nhttp {\naccess_log logs/access.log;\nclient_body_temp_path temp/client_body;\nproxy_temp_path temp/proxy;\nfastcgi_temp_path temp/fastcgi;\nuwsgi_temp_path temp/uwsgi;\nscgi_temp_path temp/scgi;\n${server}\n}\n`);
  const args = ['-p', prefix, '-c', 'nginx.conf'];
  const syntax = spawnSync(binary, [...args, '-t'], { encoding: 'utf8', windowsHide: true });
  assert.equal(syntax.status, 0, syntax.error?.message || syntax.stderr);
  nginx = spawn(binary, args, { stdio: 'ignore', windowsHide: true });
  let ready = false;
  for (let attempt = 0; attempt < 50; attempt++) {
    try {
      ready = (await probe('/api/v1/users/login')) === 200;
      if (ready) break;
    } catch { /* 只在独立代理启动窗口内重试连接。 */ }
    await setTimeout(100);
  }
  assert.ok(ready, 'Nginx did not become ready');
  const blocked = [
    '/api/v1/internal/ocr',
    '/api/v1/internal/ocr/',
    '/api/v1/internal/ocr/aliyun/health',
    '/api;edge=1/v1/internal/ocr/liteparse',
    '/api/v1;probe=value/internal/ocr/liteparse',
    '/api/v1/internal;probe/ocr/liteparse',
    '/api/v1/internal/ocr;probe=value/liteparse',
    '/api/v1;a=1/internal;b=2/ocr;c=3/liteparse',
    '/api/v1/internal;a=1;b=2/ocr/liteparse',
    '/api/v1%3Bprobe%3Dvalue/internal/ocr/liteparse',
    '/api/v1;probe=x/internal;probe/ocr;mode=x/liteparse',
    '/api/v1/internal%3bprobe/ocr%3Bmode%3Dfast/liteparse',
    '/api/v1/internal/%6fcr/aliyun/health',
    '/api//v1/internal/ocr/liteparse',
    '/proxy-ws/api/v1/internal/ocr/aliyun/health',
    '/proxy-ws/api/v1;probe=x/internal/ocr/liteparse',
    '/proxy-ws/api/v1/internal%3Bprobe/ocr/liteparse',
    '/proxy-ws/api/v1/internal/%6fcr/liteparse',
    '/proxy-ws/chat/../../api/v1/internal/ocr/liteparse',
    '/proxy-ws/chat/..;/api/v1/internal/ocr/liteparse',
    '/proxy-ws/chat/%2e%2e%3b/api/v1/internal/ocr/liteparse'
  ];
  for (const uri of blocked) {
    const before = forwarded.length;
    assert.equal(await probe(uri), 404, `OCR path was not blocked: ${uri}`);
    assert.equal(forwarded.length, before, `OCR path reached upstream: ${uri}`);
  }
  // 同名片段不能误伤正常接口，且上游必须收到完整的请求路径。
  for (const uri of [
    '/api/v1/users/login',
    '/api/v1/internal-tools/ocr/liteparse',
    '/api/v1/internal/ocr-tools/health',
    '/api/v1/internal/ocr-tools/liteparse',
    '/api/v1/internal;probe=1/other/liteparse'
  ]) {
    assert.equal(await probe(uri), 200, uri);
    assert.equal(forwarded.at(-1), uri);
  }
  assert.equal(await probe('/proxy-ws/chat/test-session', true), 101);
  assert.ok(forwarded.includes('/chat/test-session'));
  console.log(`NGINX_OCR=PASS blocked=${blocked.length} normal_api=PASS websocket=101`);
} finally {
  if (nginx) {
    spawnSync(binary, ['-p', prefix, '-c', 'nginx.conf', '-s', 'quit'], { stdio: 'ignore', windowsHide: true });
  }
  await new Promise(resolve => backend.close(resolve));
}

function probe(uri, upgrade = false) {
  return new Promise((resolve, reject) => {
    const req = request({ host: '127.0.0.1', port: proxyPort, path: uri, method: 'GET',
      headers: upgrade ? { Connection: 'Upgrade', Upgrade: 'websocket', 'Sec-WebSocket-Key': 'dGVzdC10ZXN0LXRlc3QtdA==', 'Sec-WebSocket-Version': '13' } : {} }, res => {
      res.resume();
      resolve(res.statusCode);
    });
    req.on('upgrade', (res, socket) => { socket.destroy(); resolve(res.statusCode); });
    req.on('error', reject);
    req.setTimeout(3000, () => req.destroy(new Error('proxy probe timed out')));
    req.end();
  });
}
