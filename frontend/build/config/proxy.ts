import type { HttpProxy, ProxyOptions } from 'vite';
import { bgRed, bgYellow, green, lightBlue } from 'kolorist';
import { consola } from 'consola';
import { createServiceConfig } from '../../src/utils/service';

/**
 * Set http proxy
 *
 * @param env - The current env
 * @param enable - If enable http proxy
 */
export function createViteProxy(env: Env.ImportMeta, enable: boolean) {
  const isEnableHttpProxy = enable && env.VITE_HTTP_PROXY === 'Y';

  if (!isEnableHttpProxy) return undefined;

  const isEnableProxyLog = env.VITE_PROXY_LOG === 'Y';

  const { baseURL, proxyPattern, other } = createServiceConfig(env);

  const proxy: Record<string, ProxyOptions> = createProxyItem({ baseURL, proxyPattern }, isEnableProxyLog);

  other.forEach(item => {
    Object.assign(proxy, createProxyItem(item, isEnableProxyLog));
  });

  return proxy;
}

function createProxyItem(item: App.Service.ServiceConfigItem, enableLog: boolean) {
  const proxy: Record<string, ProxyOptions> = {};

  proxy[item.proxyPattern] = {
    target: item.baseURL,
    changeOrigin: true,
    // HTTP 和 WebSocket upgrade 都必须在转发前拒绝内部 OCR，避免代理把外部请求变成 loopback。
    bypass: req => (isInternalOcrPath(req.url, item) ? false : undefined),
    configure: (_proxy: HttpProxy.Server, options: ProxyOptions) => {
      _proxy.on('proxyReq', (_proxyReq, req, _res) => {
        if (!enableLog) return;

        const requestUrl = `${lightBlue('[proxy url]')}: ${bgYellow(` ${req.method} `)} ${green(`${item.proxyPattern}${req.url}`)}`;

        const proxyUrl = `${lightBlue('[real request url]')}: ${green(`${options.target}${req.url}`)}`;

        consola.log(`${requestUrl}\n${proxyUrl}`);
      });
      _proxy.on('error', (_err, req, _res) => {
        if (!enableLog) return;
        consola.log(bgRed(`Error: ${req.method} `), green(`${options.target}${req.url}`));
      });
    },
    ws: /^wss?:\/\//.test(item.baseURL),
    rewrite: path => path.replace(new RegExp(`^${item.proxyPattern}`), '')
  };

  return proxy;
}

function isInternalOcrPath(url: string | undefined, item: App.Service.ServiceConfigItem): boolean {
  try {
    const targetBasePath = new URL(item.baseURL, 'http://proxy.invalid').pathname;
    const requestPath = (url ?? '').slice(item.proxyPattern.length).split('?')[0];
    // 对齐后端对编码、矩阵参数、重复斜线及点段的处理，再检查实际目标路径。
    const decodedPath = decodeURIComponent(`${targetBasePath}/${requestPath}`)
      .replaceAll('\\', '/')
      .replace(/;[^/]*/g, '')
      .replace(/\/+/g, '/');
    const normalizedPath = new URL(decodedPath, 'http://proxy.invalid').pathname;
    return /^\/api\/v1\/internal\/ocr(?:\/|$)/.test(normalizedPath);
  } catch {
    // 非法编码不能带着不确定的路径语义进入内部代理。
    return true;
  }
}
