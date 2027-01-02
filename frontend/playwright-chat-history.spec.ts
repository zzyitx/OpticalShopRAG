import process from 'node:process';
import type { Page, WebSocketRoute } from '@playwright/test';
import { expect, test } from '@playwright/test';

test.use({
  baseURL: process.env.PLAYWRIGHT_TEST_BASE_URL || 'http://127.0.0.1:9527',
  channel: process.env.PLAYWRIGHT_CHANNEL
});

const count = 48;
const history = Array.from({ length: count }, (_, i) => ({
  role: 'assistant',
  content: `第 ${i + 1} 条回答\n\n来源#1: 手册.pdf | 第 ${i + 1} 页。`,
  conversationId: 'B',
  generationId: `B-${i + 1}`,
  referenceMappings: { 1: { fileName: '手册.pdf', pageNumber: i + 1 } }
}));

async function openHistory(page: Page, admin: boolean, empty = false) {
  const errors: string[] = [];
  let socket: WebSocketRoute;
  page.on('pageerror', e => errors.push(e.message));
  page.on('console', msg => {
    if (msg.type() === 'error') errors.push(msg.text());
  });
  await page.addInitScript(() => {
    localStorage.setItem('PaiSmart_token', JSON.stringify('chat-test'));
    window.open = () => null;
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText: (text: string) => localStorage.setItem('copied', text) }
    });
  });
  await page.routeWebSocket('**/proxy-ws/**', ws => {
    socket = ws;
    ws.send(JSON.stringify({ type: 'connection', sessionId: 'sample' }));
  });
  await page.route('https://fonts.googleapis.com/**', route => route.fulfill({ contentType: 'text/css', body: '' }));
  await page.route(/^https:\/\/api\.(iconify\.design|simplesvg\.com|unisvg\.com)\//, route => {
    const url = new URL(route.request().url());
    return route.fulfill({ json: { prefix: url.pathname.slice(1).replace('.json', ''), icons: {} } });
  });
  await page.route(/\/(proxy-default|api\/v1)\//, route => {
    const { pathname, searchParams } = new URL(route.request().url());
    const ok = (data: unknown) => route.fulfill({ json: { code: 200, data } });
    if (pathname.endsWith('/users/me')) {
      return ok({
        id: 42,
        username: 'chat-test',
        role: admin ? 'ADMIN' : 'USER',
        permissions: admin ? ['*'] : [],
        orgTags: []
      });
    }
    if (pathname.endsWith('/users/conversations')) {
      if (empty) return ok([]);
      return ok(['A', 'B'].map(id => ({ conversationId: id, title: `会话${id}`, status: 'ACTIVE' })));
    }
    if (pathname.endsWith('/admin/users/list')) return ok({ content: [{ userId: 2, username: '用户乙' }] });
    if (pathname.endsWith('/chat/websocket-token')) return ok({ cmdToken: 'test' });
    if (pathname.endsWith('/conversation')) {
      if (searchParams.has('start_date')) return ok([]);
      const long = searchParams.has('userid') || searchParams.get('conversationId') === 'B';
      if (!long) return ok([{ role: 'user', content: '短会话' }]);
      // 两个问题都在首屏范围外。误用局部下标会把末尾引用关联到更早的问题。
      return ok([
        { role: 'user', content: '更早问题' },
        ...history.slice(0, count / 2),
        { role: 'user', content: '原始问题' },
        ...history.slice(count / 2)
      ]);
    }
    return ok(null);
  });
  await page.goto(admin ? '/#/chat-history' : '/#/chat', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText(empty ? '选择或创建一个对话' : '短会话')).toBeVisible({ timeout: 20000 });
  const selectLong = async () => {
    if (admin) {
      await page.locator('#header-extra .n-select').click();
      await page.getByText('用户乙', { exact: true }).click();
    } else {
      await page.getByText('会话B', { exact: true }).click();
    }
    await expect(page.getByText(`第 ${count} 条回答`, { exact: true })).toBeInViewport();
  };
  const frame = (payload: object) =>
    socket.send(JSON.stringify({ generationId: 'stream', conversationId: 'B', ...payload }));
  if (!empty) await selectLong();
  return { errors, selectLong, frame };
}

for (const admin of [false, true]) {
  test(`${admin ? '管理员' : '普通用户'}长历史优先显示末尾，上翻保持阅读位置，切换后重置`, async ({ page }) => {
    const { errors, selectLong } = await openHistory(page, admin);
    const messages = page.locator('.vp-doc');
    const initial = await messages.count();
    expect(initial).toBeLessThan(count);
    await expect(page.getByText('原始问题')).toHaveCount(0);
    await messages.last().locator('.source-file-link').click();
    const preview = await page.evaluate(() => {
      const key = Object.keys(localStorage).find(name => name.startsWith('reference-preview:'));
      return key && JSON.parse(localStorage.getItem(key)!);
    });
    expect(preview).toMatchObject({ pageNumber: count, sessionId: `B-${count}` });
    if (!admin) expect(preview.retrievalQuery).toBe('原始问题');
    await page.getByRole('button', { name: '复制回答' }).last().click();
    expect(await page.evaluate(() => localStorage.getItem('copied'))).toBe(history.at(-1)!.content);

    const firstText = `第 ${count - initial + 1} 条回答`;
    const first = page.getByText(firstText, { exact: true });
    const before = await first.evaluate(node => {
      node.closest('.n-scrollbar-container')!.scrollTop = 0;
      return node.getBoundingClientRect().top;
    });
    await expect.poll(() => messages.count()).toBeGreaterThan(initial);
    await expect(messages.first().locator('.source-file-link')).toBeVisible();
    await expect.poll(async () => Math.abs((await first.boundingBox())!.y - before)).toBeLessThan(2);

    const expand = page.getByRole('button', { name: /展开全部/ });
    await expand.focus();
    await expand.press('Enter');
    await expect(page.getByText('原始问题')).toBeVisible();
    await expect(messages).toHaveCount(count);
    await expect(first).toBeInViewport();
    if (admin) {
      await expect(page.locator('.chat-input-shell')).toHaveCount(0);
      await page.locator('#header-extra .n-select').hover();
      await page.locator('#header-extra .n-select .n-base-clear').click();
    } else {
      await page.getByText('会话A', { exact: true }).click();
    }
    await expect(page.getByText('短会话')).toBeVisible();
    await expect(expand).toHaveCount(0);
    await selectLong();
    await expect(messages).toHaveCount(initial);
    expect(errors).toEqual([]);
  });

  test(`${admin ? '管理员' : '普通用户'}键盘上翻、按日期筛出空结果、清空筛选后重置`, async ({ page }) => {
    const { errors } = await openHistory(page, admin);
    const messages = page.locator('.vp-doc');
    const initial = await messages.count();
    const region = page.getByRole('region', { name: '消息列表' });
    await region.press('Home');
    await expect.poll(() => messages.count()).toBeGreaterThan(initial);
    const picker = page.locator('#header-extra .n-date-picker');
    await picker.locator('input').first().click();
    const dates = page.locator('.n-date-panel-date:not(.n-date-panel-date--excluded)');
    await dates.first().click();
    await dates.nth(1).click();
    await page.locator('.n-date-panel-actions button').last().click();
    await expect(page.getByText(admin ? '暂无数据' : '开始新对话', { exact: true })).toBeVisible();
    await expect(messages).toHaveCount(0);
    await picker.hover();
    await picker.locator('.n-base-clear').click();
    await expect(page.getByText(`第 ${count} 条回答`, { exact: true })).toBeInViewport();
    await expect(messages).toHaveCount(initial);
    expect(errors).toEqual([]);
  });
}

test('高屏首批消息未撑满视口时，键盘仍可展开全文并继续回看', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 5000 });
  const { errors } = await openHistory(page, false);
  const region = page.getByRole('region', { name: '消息列表' });
  const scrollRange = () =>
    region.evaluate(node => {
      const view = node.closest('.n-scrollbar-container')!;
      return view.scrollHeight - view.clientHeight;
    });
  expect(await scrollRange()).toBe(0);
  await page.getByRole('button', { name: /展开全部/ }).press('Enter');
  await expect(page.getByText('更早问题')).toBeVisible();
  expect(await scrollRange()).toBeGreaterThan(0);
  await expect(page.getByText(`第 ${count} 条回答`, { exact: true })).toBeInViewport();
  await expect(region).toBeFocused();
  await page.keyboard.press('Home');
  await expect(page.getByText('更早问题')).toBeInViewport();
  await page.keyboard.press('Tab');
  await expect(page.getByRole('button', { name: '复制回答' }).first()).toBeFocused();
  expect(errors).toEqual([]);
});

test('发送后跟随流式输出，手动上翻后后续分片不打断阅读', async ({ page }) => {
  const { frame, errors } = await openHistory(page, false);
  await page.clock.install();
  const first = page.locator('.vp-doc').first();
  await first.evaluate(node => {
    node.closest('.n-scrollbar-container')!.scrollTop = 300;
  });
  const input = page.locator('.chat-input-shell textarea');
  await input.fill('继续');
  await input.press('Enter');
  await expect(page.getByText('继续', { exact: true })).toBeInViewport();
  frame({ type: 'start' });
  frame({ type: 'chunk', chunk: `${'开始回答\n\n'.repeat(30)}第一段` });
  await expect(page.getByText('第一段', { exact: true })).toBeInViewport();
  const anchor = await first.evaluate(node => {
    node.closest('.n-scrollbar-container')!.scrollTop = 300;
    return node.getBoundingClientRect().top;
  });
  frame({ type: 'chunk', chunk: '\n\n第二段' });
  frame({ type: 'completion', status: 'finished' });
  await expect(page.getByText('第二段', { exact: true })).toBeVisible();
  // 推进浏览器时钟，覆盖之前正文渲染安排的延时滚底。
  await page.clock.runFor(250);
  await expect(page.getByText('第二段', { exact: true })).not.toBeInViewport();
  expect(Math.abs((await first.boundingBox())!.y - anchor)).toBeLessThan(2);
  expect(errors).toEqual([]);
});

test('空列表首次发送，服务端分配会话编号后提问和回答仍然可见', async ({ page }) => {
  const { frame, errors } = await openHistory(page, false, true);
  const input = page.locator('.chat-input-shell textarea');
  await input.fill('首次提问');
  await input.press('Enter');
  await expect(page.getByText('首次提问', { exact: true })).toBeInViewport();
  frame({ type: 'start' });
  frame({ type: 'chunk', chunk: '首次回答' });
  frame({ type: 'completion', status: 'finished' });
  await expect(page.getByText('首次回答', { exact: true })).toBeInViewport();
  await expect(page.getByText('首次提问', { exact: true })).toBeInViewport();
  expect(errors).toEqual([]);
});

test('回看历史时，重连补入回答或停止空回答都不应跳回底部', async ({ page }) => {
  const { frame, errors } = await openHistory(page, false);
  const region = page.getByRole('region', { name: '消息列表' });
  const readEarlier = async () => {
    const first = page.locator('.vp-doc').first();
    const text = (await first.locator('p').first().textContent())!;
    await region.press('Home');
    await expect(first.locator('p').first()).not.toHaveText(text);
    const anchor = page.getByText(text, { exact: true });
    await expect(anchor).toBeInViewport();
    return anchor;
  };

  await page.route('**/chat/active-generation', route =>
    route.fulfill({
      json: {
        code: 200,
        data: {
          generationId: 'restored',
          conversationId: 'B',
          question: '恢复的问题',
          content: '恢复的回答',
          status: 'COMPLETED'
        }
      }
    })
  );
  const reading = await readEarlier();
  frame({ type: 'connection', sessionId: 'reconnected' });
  await expect(page.getByText('恢复的回答')).toBeVisible();
  await expect.soft(reading).toBeInViewport();

  const input = page.locator('.chat-input-shell textarea');
  await input.fill('新问题');
  await input.press('Enter');
  await expect(page.getByText('新问题')).toBeInViewport();
  frame({ type: 'start' });
  const another = await readEarlier();
  const stop = page.locator('.chat-input-shell button');
  await stop.click();
  await expect(stop).toBeDisabled();
  await expect(another).toBeInViewport();
  expect(errors).toEqual([]);
});
