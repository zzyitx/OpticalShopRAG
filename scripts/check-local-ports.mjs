import { createConnection } from 'node:net';

// 仅做本机 TCP 快检。超时单独报告，避免把暂时无响应误判为没有进程监听。
function probe(host, port) {
  return new Promise(resolve => {
    const socket = createConnection({ host, port });
    function finish(status) {
      socket.destroy();
      resolve(status);
    }
    socket.once('connect', () => finish('OPEN'));
    socket.once('error', error => finish(error.code ?? 'ERROR'));
    socket.setTimeout(300, () => finish('ETIMEDOUT'));
  });
}

const args = process.argv.slice(2);
if (args.length > 8 || args.some(arg => !/^[1-9]\d{0,4}$/.test(arg) || Number(arg) > 65535)) {
  console.error('用法：node scripts/check-local-ports.mjs [端口 ...]，最多 8 个，范围 1 至 65535');
  process.exitCode = 2;
} else {
  const ports = args.length ? [...new Set(args.map(Number))] : [9527, 8081];
  // 最多并发 16 个连接。开发服务可能只绑定一个地址族，任一连通即可。
  const results = await Promise.all(ports.map(port => Promise.all([probe('127.0.0.1', port), probe('::1', port)])));
  results.forEach(([ipv4, ipv6], index) => {
    console.log(ports[index], '127.0.0.1=' + ipv4, '::1=' + ipv6);
    if (ipv4 !== 'OPEN' && ipv6 !== 'OPEN') process.exitCode = 1;
  });
}
