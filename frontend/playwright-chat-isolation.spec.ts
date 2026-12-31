import type { Buffer } from 'node:buffer';
import process from 'node:process';
import type { Page, Route, WebSocketRoute } from '@playwright/test';
import { expect, test } from '@playwright/test';

test.use({
  baseURL: process.env.PLAYWRIGHT_TEST_BASE_URL || 'http://127.0.0.1:9527',
  channel: process.env.PLAYWRIGHT_CHANNEL
});

async function openChat(page: Page) {
  const outgoing: (string | Buffer)[] = [];
  const histories: string[] = [];
  const errors: string[] = [];
  let socket: WebSocketRoute;
  page.on('pageerror', e => errors.push(e.message));
  page.on('console', msg => {
    if (msg.type() === 'error') errors.push(msg.text());
  });
  await page.addInitScript(() => localStorage.setItem('PaiSmart_token', JSON.stringify('chat-test')));
  await page.routeWebSocket('**/proxy-ws/**', ws => {
    socket = ws;
    ws.onMessage(data => outgoing.push(data));
    ws.send(JSON.stringify({ type: 'connection', sessionId: 'sample' }));
  });
  await page.route('**/proxy-default/**', async route => {
    const url = new URL(route.request().url());
    const ok = (data: unknown) => route.fulfill({ json: { code: 200, data } });
    if (url.pathname.endsWith('/users/me')) {
      return ok({ id: 42, username: 'chat-test', role: 'ADMIN', permissions: ['*'], orgTags: [] });
    }
    if (url.pathname.endsWith('/users/conversations')) {
      return ok(['A', 'B', 'C'].map(id => ({ conversationId: id, title: `会话${id}`, status: 'ACTIVE' })));
    }
    if (url.pathname.endsWith('/users/conversation')) {
      const id = url.searchParams.get('conversationId') || '';
      histories.push(id);
      return ok([
        { role: 'user', content: `问题${id}`, conversationId: id },
        { role: 'assistant', content: `答案${id}`, status: 'finished', conversationId: id }
      ]);
    }
    if (url.pathname.endsWith('/chat/websocket-token')) return ok({ cmdToken: 'test' });
    return ok(null);
  });
  await page.goto('/#/chat', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('答案A', { exact: true })).toBeVisible({ timeout: 20000 });
  const input = page.locator('.chat-input-shell textarea');
  const send = async () => {
    const previous = outgoing.length;
    await input.fill('新问题');
    await input.press('Enter');
    await expect.poll(() => outgoing.slice(previous)).toContain('新问题');
  };
  const frame = (payload: object) => socket.send(JSON.stringify(payload));
  const select = (id: string) => page.getByText(`会话${id}`, { exact: true }).click();
  return { input, send, frame, select, histories, outgoing, errors };
}

const generation = { generationId: 'run-A', conversationId: 'A' };

async function openPendingSnapshot(page: Page) {
  const chat = await openChat(page);
  const endpoint = '**/chat/generation/run-A';
  const reads: Route[] = [];
  await page.route(endpoint, route => {
    reads.push(route);
  });
  const respond = async (index: number, status: string) => {
    const finished = page.waitForResponse(endpoint);
    const data = { ...generation, status, content: '快照回答' };
    await reads[index].fulfill({ json: { code: 200, data } });
    await (await finished).finished();
  };
  await page.clock.install({ time: 0 });
  await page.clock.pauseAt(1000);
  await chat.send();
  chat.frame({ type: 'start', ...generation });
  chat.frame({ type: 'chunk', ...generation, chunk: '正在回答' });
  await expect(page.getByText('正在回答', { exact: true })).toBeVisible();
  await page.clock.runFor(8000);
  await expect.poll(() => reads.length).toBe(1);
  return { chat, reads, respond };
}

test('生成快照未返回时只查一次，仍在生成时下一拍继续查询', async ({ page }) => {
  const { chat, reads, respond } = await openPendingSnapshot(page);
  await page.clock.runFor(6000);
  expect(reads).toHaveLength(1);
  await respond(0, 'STREAMING');
  await page.clock.runFor(2000);
  await expect.poll(() => reads.length).toBe(2);
  await respond(1, 'COMPLETED');
  await expect(page.getByText('快照回答', { exact: true })).toBeVisible();
  expect(chat.errors).toEqual([]);
});

test('输入框卸载后忽略迟到的生成快照', async ({ page }) => {
  const { chat, respond } = await openPendingSnapshot(page);
  await page.goto('/#/chat?preview=reference');
  await expect(chat.input).toHaveCount(0);
  await respond(0, 'COMPLETED');
  await page.goto('/#/chat');
  await expect(chat.input).toBeVisible();
  await expect(page.getByText('正在回答', { exact: true })).toBeVisible();
  expect(chat.errors).toEqual([]);
});

test('切换后旧会话分片和完成帧不得改写新会话', async ({ page }) => {
  const chat = await openChat(page);
  await chat.send();
  chat.frame({ type: 'start', ...generation });
  chat.frame({ type: 'chunk', ...generation, chunk: '正在回答' });
  await expect(page.getByText('正在回答', { exact: true })).toBeVisible();
  await chat.select('B');
  await expect(page.getByText('答案B', { exact: true })).toBeVisible();
  chat.frame({ type: 'chunk', ...generation, chunk: '旧分片' });
  chat.frame({ type: 'completion', ...generation, status: 'finished' });
  // 同一连接上的下一条回答用来确认之前的帧已送达，避免靠等待时间判定。
  await chat.send();
  const next = { generationId: 'run-B', conversationId: 'B' };
  chat.frame({ type: 'start', ...next });
  chat.frame({ type: 'chunk', ...next, chunk: '新回答' });
  await expect(page.getByText('新回答', { exact: true })).toBeVisible();
  await expect(page.getByText('答案B', { exact: true })).toBeVisible();
  await expect(page.getByText(/旧分片/)).toHaveCount(0);
  expect(chat.histories).toEqual(['A', 'B']);
  expect(chat.errors).toEqual([]);
});

test('连续相同分片逐条显示，落库失败仍保留回答并提示', async ({ page }) => {
  const chat = await openChat(page);
  await chat.send();
  chat.frame({ type: 'start', ...generation });
  const chunk = { type: 'chunk', ...generation, chunk: '同' };
  chat.frame(chunk);
  await expect(page.getByText('同', { exact: true })).toBeVisible();
  chat.frame(chunk);
  chat.frame({
    type: 'completion',
    ...generation,
    status: 'finished',
    persistenceDegraded: true,
    persistenceWarning: '回复未保存'
  });
  await expect(page.getByText('同同', { exact: true })).toBeVisible();
  await expect(page.getByText('回复未保存')).toBeVisible();
  expect(chat.errors).toEqual([]);
});

test('迟到的历史结果不能覆盖后选的会话', async ({ page }) => {
  const chat = await openChat(page);
  let release!: () => void;
  const delayed = new Promise<void>(resolve => {
    release = resolve;
  });
  await page.route('**/users/conversation?conversationId=B', async route => {
    await delayed;
    await route.fallback();
  });
  const requested = page.waitForRequest('**/users/conversation?conversationId=B');
  await chat.select('B');
  await requested;
  await chat.select('C');
  await expect(page.getByText('答案C', { exact: true })).toBeVisible();
  const finished = page.waitForResponse('**/users/conversation?conversationId=B');
  release();
  await (await finished).finished();
  await page.evaluate(
    () =>
      new Promise<void>(resolve => {
        requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
      })
  );
  await expect(page.getByText('答案C', { exact: true })).toBeVisible();
  expect(chat.histories).toEqual(['A', 'C', 'B']);
  expect(chat.errors).toEqual([]);
});

test('空白回车和输入法确认不发送，限流提示显示实际秒数', async ({ page }) => {
  const chat = await openChat(page);
  await chat.input.press('Enter');
  await chat.input.fill('编辑中');
  await chat.input.dispatchEvent('keydown', { key: 'Enter', isComposing: true });
  await chat.send();
  expect(chat.outgoing).toEqual(['新问题']);
  chat.frame({ type: 'error', code: 429, message: '限流', retryAfterSeconds: 30 });
  await expect(page.getByText(/\d+ 秒后可重新发送/)).toBeVisible();
  expect(chat.errors).toEqual([]);
});

test('取停止令牌时切换会话不能误停新会话，生成中禁止用日期筛选覆盖回答', async ({ page }) => {
  const chat = await openChat(page);
  let release!: () => void;
  const delayed = new Promise<void>(resolve => {
    release = resolve;
  });
  await page.route('**/chat/websocket-token', async route => {
    await delayed;
    await route.fallback();
  });
  await chat.send();
  chat.frame({ type: 'start', ...generation });
  chat.frame({ type: 'chunk', ...generation, chunk: '首个回答' });
  await expect(page.getByText('首个回答', { exact: true })).toBeVisible();
  await expect(page.locator('#header-extra .n-date-picker input').first()).toBeDisabled();
  const requested = page.waitForRequest('**/chat/websocket-token');
  await page.locator('.chat-input-shell button').click();
  await requested;
  await chat.select('B');
  await expect(page.getByText('答案B', { exact: true })).toBeVisible();
  const finished = page.waitForResponse('**/chat/websocket-token');
  release();
  await (await finished).finished();
  await chat.send();
  expect(chat.outgoing).toEqual(['新问题', '新问题']);
  expect(chat.errors).toEqual([]);
});

test('管理员切换历史筛选用户时，旧结果不能覆盖新用户历史', async ({ page }) => {
  const chat = await openChat(page);
  let release!: () => void;
  const delayed = new Promise<void>(resolve => {
    release = resolve;
  });
  await page.route('**/admin/users/list?*', route =>
    route.fulfill({
      json: {
        code: 200,
        data: {
          content: [
            { userId: 1, username: '测试甲' },
            { userId: 2, username: '测试乙' }
          ]
        }
      }
    })
  );
  await page.route('**/admin/conversation*', async route => {
    const id = new URL(route.request().url()).searchParams.get('userid');
    if (id === '1') await delayed;
    return route.fulfill({
      json: {
        code: 200,
        data: [
          {
            role: 'user',
            content: ({ '1': '甲历史', '2': '乙历史' } as Record<string, string>)[id || ''] || '全部记录'
          }
        ]
      }
    });
  });
  await page.goto('/#/chat-history', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('全部记录', { exact: true })).toBeVisible();
  const choose = async (name: string) => {
    await page.locator('#header-extra .n-select').click();
    await page.locator('.n-base-select-option').filter({ hasText: name }).click();
  };
  const requested = page.waitForRequest('**/admin/conversation?userid=1');
  await choose('测试甲');
  await requested;
  await choose('测试乙');
  await expect(page.getByText('乙历史', { exact: true })).toBeVisible();
  const finished = page.waitForResponse('**/admin/conversation?userid=1');
  release();
  await (await finished).finished();
  await page.evaluate(
    () =>
      new Promise<void>(resolve => {
        requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
      })
  );
  await expect(page.getByText('乙历史', { exact: true })).toBeVisible();
  expect(chat.errors).toEqual([]);
});

test('切换接口未返回前再次选择，最终应停在最后一次点击的会话', async ({ page }) => {
  const chat = await openChat(page);
  let release!: () => void;
  const delayed = new Promise<void>(resolve => {
    release = resolve;
  });
  await page.route('**/users/conversations/B/switch', async route => {
    await delayed;
    await route.fallback();
  });
  const requested = page.waitForRequest('**/users/conversations/B/switch');
  await chat.select('B');
  await requested;
  await chat.select('C');
  release();
  await expect(page.getByText('答案C', { exact: true })).toBeVisible();
  expect(chat.errors).toEqual([]);
});
