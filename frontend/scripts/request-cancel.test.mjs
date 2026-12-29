import assert from 'node:assert/strict';
import { test } from 'node:test';
import client from '../packages/axios/src/index.ts';

test('自动编号的并发请求可分别取消，已完成请求从取消表释放', async () => {
  const sent = [];
  const request = client.createRequest({
    adapter(config) {
      sent.push(config);
      return new Promise(resolve => {
        config.signal.addEventListener('abort', () => resolve({ config, headers: {}, data: null }));
        if (config.url === '/done') resolve({ config, headers: {}, data: 'ok' });
      });
    }
  });
  const first = request({ url: '/first' }).catch(error => error.code);
  const second = request({ url: '/second' }).catch(error => error.code);
  await request({ url: '/done', headers: { 'X-Request-Id': 'done' } });
  const [a, b, done] = sent;
  request.cancelRequest(a.headers.get('X-Request-Id'));
  assert.equal(a.signal.aborted, true);
  assert.equal(b.signal.aborted, false);
  request.cancelAllRequest();
  assert.equal(b.signal.aborted, true);
  assert.equal(done.signal.aborted, false);
  assert.deepEqual(await Promise.all([first, second]), ['ERR_CANCELED', 'ERR_CANCELED']);
});
