import process from 'node:process';
import type { Page, Route } from '@playwright/test';
import { expect, test } from '@playwright/test';

test.use({ baseURL: 'http://127.0.0.1:9527', channel: process.env.PLAYWRIGHT_CHANNEL });

const admin = { id: 10, username: 'oldAdmin', role: 'ADMIN', permissions: ['*'], orgTags: [] };
const member = { id: 20, username: 'nextUser', role: 'USER', permissions: [], orgTags: [] };
const renewed = { token: 'oldRenewed', refreshToken: 'oldRenewedRefresh' };

function ok(route: Route, data: unknown, token?: string) {
  return route.fulfill({ json: { code: 200, data }, headers: token ? { 'New-Token': token } : undefined });
}

async function openStore(page: Page) {
  await page.addInitScript(() => {
    localStorage.setItem('PaiSmart_token', JSON.stringify('old'));
    localStorage.setItem('PaiSmart_refreshToken', JSON.stringify('oldRefresh'));
  });
  await page.routeWebSocket('**/proxy-ws/**', socket => socket.onMessage(() => socket.send('pong')));
  await page.route(/^https:\/\/api\.(iconify\.design|simplesvg\.com|unisvg\.com)\//, route => {
    const url = new URL(route.request().url());
    return route.fulfill({ json: { prefix: url.pathname.slice(1).replace('.json', ''), icons: {} } });
  });
  await page.route('**/proxy-default/**', route => {
    const { pathname } = new URL(route.request().url());
    if (pathname.endsWith('/users/me')) {
      const current = route.request().headers().authorization?.startsWith('Bearer next');
      return ok(route, current ? member : admin);
    }
    if (pathname.endsWith('/users/login')) return ok(route, { token: 'next', refreshToken: 'nextRefresh' });
    if (pathname.endsWith('/auth/refreshToken')) return ok(route, renewed);
    return ok(route, []);
  });
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('眼镜店经营台', { exact: true }).last()).toBeVisible();
  await expect(page.getByRole('button', { name: admin.username })).toBeVisible();
}

test.afterEach(async ({ page }) => {
  expect(await page.pageErrors()).toEqual([]);
  expect((await page.consoleMessages()).filter(m => m.type() === 'error').map(m => m.text())).toEqual([]);
});

async function logout(page: Page) {
  await page.getByRole('button', { name: admin.username }).click();
  await page.getByText('退出登录', { exact: true }).click();
  await page
    .locator('.n-dialog')
    .getByRole('button', { name: /^确\s*认$/ })
    .click();
  await expect(page.getByPlaceholder('请输入用户名')).toBeVisible();
}

async function login(page: Page) {
  await page.getByPlaceholder('请输入用户名').fill(member.username);
  await page.getByPlaceholder('请输入密码', { exact: true }).fill('Mock12345');
  await page.getByRole('button', { name: '登录账号' }).click();
  await expect(page.getByRole('button', { name: member.username })).toBeVisible();
}

function readSession(page: Page) {
  return page.evaluate(() =>
    ['token', 'refreshToken'].map(key => JSON.parse(localStorage.getItem(`PaiSmart_${key}`) || 'null'))
  );
}

async function switchToLibrary(page: Page) {
  await page.evaluate(() => {
    location.hash = '#/knowledge-base';
  });
  await expect(page.getByText('文件列表', { exact: true })).toBeVisible();
}

async function holdRequest(page: Page, url: string, reply: (route: Route) => Promise<void>) {
  let release!: () => void;
  const wait = new Promise<void>(resolve => {
    release = resolve;
  });
  await page.route(
    url,
    async route => {
      await wait;
      await reply(route);
    },
    { times: 1 }
  );
  const sent = page.waitForRequest(url);
  await switchToLibrary(page);
  const request = await sent;
  return async () => {
    release();
    await (await request.response())?.finished();
    await page.evaluate(
      () =>
        new Promise(resolve => {
          requestAnimationFrame(() => requestAnimationFrame(resolve));
        })
    );
  };
}

for (const code of [200, 500, 8888]) {
  test(`换号前的资料响应 ${code} 不得改写或退出当前用户`, async ({ page }) => {
    await openStore(page);
    const deliver = await holdRequest(page, '**/users/me', route =>
      route.fulfill({ json: { code, data: admin, message: '旧请求' } })
    );
    await logout(page);
    await login(page);
    await deliver();
    expect(await readSession(page)).toEqual(['next', 'nextRefresh']);
    await expect(page.getByRole('button', { name: member.username })).toBeVisible();
  });
}

test('退出后迟到的续签头不能恢复旧会话', async ({ page }) => {
  await openStore(page);
  const deliver = await holdRequest(page, '**/documents/accessible*', route => ok(route, [], 'oldRotated'));
  await logout(page);
  await deliver();
  expect(await readSession(page)).toEqual([null, null]);
});

for (const success of [true, false]) {
  test(`换号前的刷新${success ? '成功' : '失败'}不改变新账号，也不能以新账号重试`, async ({ page }) => {
    await openStore(page);
    let calls = 0;
    await page.route('**/documents/accessible*', route => {
      calls += 1;
      if (calls === 1) return route.fulfill({ json: { code: 9999, message: '需要续签' } });
      return ok(route, []);
    });
    const deliver = await holdRequest(page, '**/auth/refreshToken', route =>
      success ? ok(route, renewed) : route.fulfill({ json: { code: 500, message: '旧刷新失败' } })
    );
    await logout(page);
    await login(page);
    const prior = calls;
    await deliver();
    expect(await readSession(page)).toEqual(['next', 'nextRefresh']);
    expect(calls).toBe(prior);
  });
}

test('新账号读取资料时收到的续签令牌可以用于后续请求', async ({ page }) => {
  await openStore(page);
  await logout(page);
  await page.route('**/users/me', route => ok(route, member, 'nextRotated'), { times: 1 });
  await login(page);
  expect(await readSession(page)).toEqual(['nextRotated', 'nextRefresh']);
  const request = page.waitForRequest('**/documents/accessible*');
  await switchToLibrary(page);
  expect((await request).headers().authorization).toBe('Bearer nextRotated');
});

test('当前账号的过期请求成功刷新后只重试一次', async ({ page }) => {
  await openStore(page);
  const calls: (string | undefined)[] = [];
  await page.route('**/documents/accessible*', route => {
    calls.push(route.request().headers().authorization);
    if (calls.length === 1) return route.fulfill({ json: { code: 9999, message: '需要续签' } });
    return ok(route, []);
  });
  await switchToLibrary(page);
  await expect.poll(() => calls).toEqual(['Bearer old', 'Bearer oldRenewed']);
  expect(await readSession(page)).toEqual([renewed.token, renewed.refreshToken]);
});

test('同一账号正常续签后，仍接收在途资料，迟到的旧续签头不再覆写令牌', async ({ page }) => {
  await openStore(page);
  await page.route('**/documents/accessible*', route => ok(route, [], 'oldRotated'));
  const deliver = await holdRequest(page, '**/users/me', route =>
    ok(route, { ...admin, username: 'currentAdmin' }, 'staleRotation')
  );
  await expect.poll(() => readSession(page)).toEqual(['oldRotated', 'oldRefresh']);
  await deliver();
  await expect(page.getByRole('button', { name: 'currentAdmin' })).toBeVisible();
  expect(await readSession(page)).toEqual(['oldRotated', 'oldRefresh']);
});
