import { Buffer } from 'node:buffer';
import process from 'node:process';
import type { Page, Route } from '@playwright/test';
import { expect, test } from '@playwright/test';

test.use({
  baseURL: process.env.PLAYWRIGHT_TEST_BASE_URL || 'http://127.0.0.1:9527',
  channel: process.env.PLAYWRIGHT_CHANNEL,
  viewport: { width: 1640, height: 920 }
});

const md5 = '900150983cd24fb0d6963f7d28e17f72';
const mine = {
  id: 101,
  fileMd5: md5,
  fileName: '本人.txt',
  userId: '42',
  orgTagName: '门店甲',
  totalSize: 3,
  public: false,
  status: 1,
  estimatedEmbeddingTokens: 5,
  actualEmbeddingTokens: 3,
  vectorizationStatus: 'COMPLETED'
};
const shared = {
  ...mine,
  id: 202,
  fileName: '共享.txt',
  userId: '84',
  orgTagName: '门店乙',
  public: true,
  actualEmbeddingTokens: null,
  vectorizationStatus: 'FAILED'
};

async function openLibrary(page: Page, role = 'USER', initialRecords = [mine, shared]) {
  let records = [...initialRecords];
  await page.addInitScript(() => localStorage.setItem('PaiSmart_token', JSON.stringify('kb-test')));
  await page.routeWebSocket('**/proxy-ws/**', socket => socket.onMessage(() => socket.send('pong')));
  await page.route(/^https:\/\/api\.(iconify\.design|simplesvg\.com|unisvg\.com)\//, route => {
    const url = new URL(route.request().url());
    return route.fulfill({
      json: {
        prefix: url.pathname.slice(1).replace('.json', ''),
        icons: {},
        not_found: url.searchParams.get('icons')?.split(',')
      }
    });
  });
  // 预览、删除、上传和重试全部由本地夹具响应，避免读写真正的文档。
  await page.route('**/proxy-default/**', route => {
    const request = route.request();
    const { pathname, searchParams } = new URL(request.url());
    const ok = (data: unknown) => route.fulfill({ json: { code: 200, data } });
    if (pathname.endsWith('/users/me')) {
      return ok({ id: 42, username: 'kb-test', role, permissions: ['*'], orgTags: ['A'] });
    }
    if (pathname.endsWith('/users/org-tags')) return ok({ orgTagDetails: [{ tagId: 'A', name: '门店甲' }] });
    if (pathname.endsWith('/documents/accessible')) {
      const number = Number(searchParams.get('page') || 1);
      const size = Number(searchParams.get('size') || 20);
      const data = records.slice((number - 1) * size, number * size);
      return ok({ data, size, number, totalElements: records.length });
    }
    if (pathname.endsWith('/documents/preview')) return ok({ previewType: 'text', content: '预览内容' });
    if (pathname.endsWith('/documents/download-by-md5'))
      return ok({ fileName: shared.fileName, downloadUrl: 'data:text/plain,abc' });
    if (request.method() === 'DELETE') {
      records = records.filter(item => item.userId !== searchParams.get('ownerId') || !pathname.endsWith(item.fileMd5));
    }
    if (pathname.endsWith('/upload/status')) return ok({ uploaded: [], progress: 0, totalChunks: 1 });
    if (pathname.endsWith('/upload/chunk')) return ok({ uploaded: [0], progress: 100, totalChunks: 1 });
    if (pathname.endsWith('/upload/merge')) records = [...records, mine];
    return ok({});
  });
  await page.goto('/#/knowledge-base', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('文件列表', { exact: true })).toBeVisible();
}

test.afterEach(async ({ page }) => {
  expect(await page.pageErrors()).toEqual([]);
  expect(
    (await page.consoleMessages()).filter(message => message.type() === 'error').map(message => message.text())
  ).toEqual([]);
});

function fileRow(page: Page, fileName: string) {
  return page.locator('tbody tr').filter({ hasText: fileName });
}

async function deleteFile(page: Page, fileName: string, ownerId: string) {
  const sent = page.waitForRequest(req => req.method() === 'DELETE');
  await fileRow(page, fileName)
    .getByRole('button', { name: /^删\s*除$/ })
    .click();
  await page
    .locator('.n-popconfirm')
    .getByRole('button', { name: /^确\s*(认|定)$/ })
    .click();
  const url = new URL((await sent).url());
  expect(url.pathname).toMatch(new RegExp(`/documents/${md5}$`));
  expect(url.searchParams.get('ownerId')).toBe(ownerId);
  await expect(fileRow(page, fileName)).toHaveCount(0);
}

test('同摘要分开显示归属和向量化列，普通用户只可删除自己的文件', async ({ page }) => {
  await openLibrary(page);
  await expect(page.getByText('预估向量化', { exact: true })).toBeVisible();
  await expect(page.getByText('实际向量化', { exact: true })).toBeVisible();
  await expect(fileRow(page, mine.fileName)).toContainText('门店甲');
  await expect(fileRow(page, mine.fileName)).toContainText('3 Tokens');
  await expect(fileRow(page, shared.fileName)).toContainText('门店乙');
  await expect(fileRow(page, shared.fileName)).not.toContainText(/删除|重试向量化/);
  await deleteFile(page, mine.fileName, mine.userId);
  await expect(fileRow(page, shared.fileName)).toBeVisible();
});

test('离开知识库后迟到的向量化响应不会重启轮询，返回后可继续查询', async ({ page }) => {
  await page.clock.install();
  await openLibrary(page, 'USER', [{ ...mine, actualEmbeddingTokens: null, vectorizationStatus: 'PROCESSING' }]);
  const row = fileRow(page, mine.fileName);
  await expect(row).toContainText('向量化处理中');

  const path = '**/documents/accessible?*';
  const calls: string[] = [];
  let release!: () => void;
  const delayed = new Promise<void>(resolve => {
    release = resolve;
  });
  await page.route(path, async route => {
    calls.push(route.request().method());
    if (calls.length === 1) await delayed;
    await route.fallback();
  });
  const sent = page.waitForRequest(path);
  await page.clock.fastForward(3100);
  const pending = await sent;
  // 保持同一文档，让已卸载组件的回调仍有机会执行。
  await page.evaluate(() => {
    location.hash = '#/404';
  });
  await expect(page.getByRole('button', { name: '返回首页' })).toBeVisible();
  await expect(row).toHaveCount(0);
  release();
  const response = await pending.response();
  expect(response?.status()).toBe(200);
  await response?.finished();
  await page.clock.runFor(9500);
  expect(calls).toEqual(['GET']);

  await page.evaluate(() => {
    location.hash = '#/knowledge-base';
  });
  await expect(row).toContainText('向量化处理中');
  expect(calls).toEqual(['GET', 'GET']);
  const next = page.waitForResponse(path);
  await page.clock.fastForward(3100);
  expect((await next).status()).toBe(200);
  expect(calls).toEqual(['GET', 'GET', 'GET']);
});

test('管理员翻页后预览、下载、重试、删除指向所选上传人', async ({ page }) => {
  const fillers = Array.from({ length: 19 }, (_, index) => ({
    ...mine,
    id: index + 1,
    fileName: `示例${index}.txt`,
    fileMd5: `file${index}`
  }));
  await openLibrary(page, 'ADMIN', [mine, ...fillers, shared]);
  await page.locator('.n-pagination-item').getByText('2', { exact: true }).first().click();
  const row = fileRow(page, shared.fileName);
  await expect(row).toBeVisible();
  await expect(row).toContainText('上传人 84');
  const preview = page.waitForRequest('**/documents/preview?*');
  await row.getByRole('button', { name: /^预\s*览$/ }).click();
  expect(new URL((await preview).url()).searchParams.get('ownerId')).toBe(shared.userId);
  await expect(page.getByText('预览内容')).toBeVisible();
  const download = page.waitForRequest('**/documents/download-by-md5?*');
  await page.getByRole('button', { name: /^下\s*载$/ }).click();
  expect(new URL((await download).url()).searchParams.get('ownerId')).toBe(shared.userId);
  await page.getByRole('button', { name: /^关\s*闭$/ }).click();
  const retry = page.waitForRequest('**/vectorization/retry*');
  await row.getByRole('button', { name: '重试向量化' }).click();
  expect(new URL((await retry).url()).searchParams.get('ownerId')).toBe(shared.userId);
  await deleteFile(page, shared.fileName, shared.userId);
});

async function openSearch(page: Page) {
  await page.route('https://**/*.css*', route => route.fulfill({ contentType: 'text/css', body: '' }));
  await openLibrary(page);
  const requests: Route[] = [];
  // 保留每个检索响应，按测试指定的先后顺序返回，避免依赖网速。
  await page.route('**/search/hybrid?*', route => {
    requests.push(route);
  });
  const open = page.getByRole('button', { name: '检索知识库' });
  await open.click();
  const dialog = page.locator('.n-dialog');
  const keyword = dialog.getByPlaceholder('请输入关键字');
  const search = dialog.getByRole('button', { name: /^搜\s*索$/ });
  async function submit(query: string) {
    await keyword.fill(query);
    const count = requests.length;
    await search.click();
    await expect.poll(() => requests.length).toBe(count + 1);
    return requests[count];
  }
  return { open, dialog, keyword, search, requests, submit };
}

function replySearch(route: Route, name: string) {
  const data = [{ fileName: name, textContent: name, score: 1 }];
  return route.fulfill({ json: { code: 200, data } });
}

test('同一检索连点只请求一次，完成或失败后可再次提交', async ({ page }) => {
  const { dialog, keyword, search, requests, submit } = await openSearch(page);
  await keyword.fill('镜片');
  await search.hover();
  const box = await search.boundingBox();
  const first = await submit('镜片');
  await page.mouse.dblclick(box!.x + box!.width / 2, box!.y + box!.height / 2);
  await replySearch(first, '初次.txt');
  await expect(dialog).toContainText('来源：初次.txt');
  expect(requests).toHaveLength(1);

  const second = await submit('镜片');
  await second.fulfill({ json: { code: 500, message: '检索暂时不可用' } });
  await expect(page.getByText('检索暂时不可用')).toBeVisible();
  await expect(dialog).not.toContainText('初次.txt');
  await replySearch(await submit('镜片'), '重试.txt');
  await expect(dialog).toContainText('来源：重试.txt');
  expect(requests).toHaveLength(3);
});

test('改词和改条数均可直接检索，旧响应不会覆盖结果或提前结束加载', async ({ page }) => {
  const { dialog, submit } = await openSearch(page);
  const first = await submit('旧词');
  const second = await submit('镜片');
  await replySearch(first, '早到.txt');
  expect(await first.request().response()).toBeNull();
  await expect(dialog.locator('.n-spin')).toBeVisible();
  const limit = dialog.locator('.n-input-number input');
  await limit.fill('20');
  await limit.press('Enter');
  const latest = await submit('镜片');
  expect(new URL(latest.request().url()).searchParams.get('topK')).toBe('20');
  await replySearch(latest, '新结果.txt');
  await expect(dialog).toContainText('来源：新结果.txt');
  await replySearch(second, '迟到.txt');
  expect(await second.request().response()).toBeNull();
  await expect(dialog).toContainText('来源：新结果.txt');
  await expect(dialog).not.toContainText('迟到.txt');
});

test('检索重置和关闭后取消旧请求，重开可搜同一关键字且没有旧错误提示', async ({ page }) => {
  const { open, dialog, keyword, submit } = await openSearch(page);
  const first = await submit('镜片');
  await dialog.getByRole('button', { name: /^重\s*置$/ }).click();
  await replySearch(first, '重置前.txt');
  expect(await first.request().response()).toBeNull();
  await expect(keyword).toHaveValue('');
  await expect(dialog).not.toContainText('重置前.txt');
  const second = await submit('镜片');
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await open.click();
  await expect(keyword).toHaveValue('');
  await replySearch(await submit('镜片'), '重开.txt');
  await expect(dialog).toContainText('来源：重开.txt');
  await second.fulfill({ json: { code: 500, message: '关闭前的检索失败' } });
  expect(await second.request().response()).toBeNull();
  await expect(page.getByText('关闭前的检索失败')).toHaveCount(0);
});

test('同一知识库弹窗换号后清空条件并隔离旧账号的在途响应', async ({ page }) => {
  const { dialog, keyword, submit } = await openSearch(page);
  const first = await submit('镜片');
  const member = { id: 84, username: 'next-user', role: 'USER', permissions: ['*'], orgTags: [] };
  await page.route('**/users/me', route => route.fulfill({ json: { code: 200, data: member } }));
  // 同路由切换参数会刷新资料，弹窗组件保持挂载。
  await page.evaluate(() => {
    location.hash = '#/knowledge-base?account=next';
  });
  await expect(page.getByRole('button', { name: member.username })).toBeVisible();
  await expect(keyword).toHaveValue('');
  await replySearch(await submit('镜片'), '新账号.txt');
  await replySearch(first, '旧账号.txt');
  expect(await first.request().response()).toBeNull();
  await expect(dialog).toContainText('来源：新账号.txt');
  await expect(dialog).not.toContainText('旧账号.txt');
});

async function openUploadDialog(page: Page) {
  await page.getByRole('button', { name: /^新\s*增$/ }).click();
  const modal = page.locator('.n-dialog');
  await expect(modal).toBeVisible();
  return modal;
}

async function submitUpload(page: Page) {
  const modal = await openUploadDialog(page);
  await expect(modal.getByText('门店甲', { exact: true })).toBeVisible();
  await modal
    .locator('input[type="file"]')
    .setInputFiles({ name: mine.fileName, mimeType: 'text/plain', buffer: Buffer.from('abc') });
  await modal.getByRole('button', { name: /^保\s*存$/ }).click();
}

test('上传弹窗每次打开只查一次组织，单组织锁定，多组织切换和清空时更新大小限制', async ({ page }) => {
  await openLibrary(page);
  const a = { tagId: 'A', name: '门店甲', uploadMaxSizeMb: 1, uploadMaxSizeBytes: 1024 * 1024 };
  const b = { tagId: 'B', name: '门店乙', uploadMaxSizeMb: 2, uploadMaxSizeBytes: 2 * 1024 * 1024 };
  const calls: string[] = [];
  const orgTagDetails = [a];
  await page.route('**/users/org-tags', route => {
    calls.push(route.request().method());
    return route.fulfill({ json: { code: 200, data: { orgTagDetails } } });
  });
  const modal = await openUploadDialog(page);
  const select = modal.locator('.n-select');
  await expect(select).toContainText(a.name);
  await expect(select.locator('input')).toBeDisabled();
  await expect(modal).toContainText('不超过 1 MB');
  await modal.getByRole('button', { name: /^取\s*消$/ }).click();
  await expect(modal).toHaveCount(0);
  expect(calls).toEqual(['GET']);

  orgTagDetails.push(b);
  await openUploadDialog(page);
  await expect(select.locator('input')).toBeEnabled();
  await expect(modal).not.toContainText('不超过');
  await select.click();
  await page.locator('.n-base-select-option').getByText(a.name).click();
  await modal.locator('input[type="file"]').setInputFiles({
    name: '测试.txt',
    mimeType: 'text/plain',
    buffer: Buffer.alloc(a.uploadMaxSizeBytes + 1)
  });
  const save = modal.getByRole('button', { name: /^保\s*存$/ });
  await expect(save).toBeDisabled();
  await select.hover();
  await select.locator('.n-base-clear').click();
  await expect(modal).not.toContainText('不超过');
  await select.click();
  await page.locator('.n-base-select-option').getByText(b.name).click();
  await expect(modal).toContainText('不超过 2 MB');
  await expect(save).toBeEnabled();
  const chunk = page.waitForRequest('**/upload/chunk');
  await save.click();
  expect((await chunk).postData()).toContain('name="orgTag"\r\n\r\nB\r\n');
  expect(calls).toEqual(['GET', 'GET']);
});

test('上传弹窗重开后可以从组织查询失败中恢复，旧响应不能覆盖新组织', async ({ page }) => {
  await openLibrary(page);
  let release!: () => void;
  const delayed = new Promise<void>(resolve => {
    release = resolve;
  });
  const path = '**/users/org-tags';
  await page.route(
    path,
    async route => {
      await delayed;
      await route.fulfill({ json: { code: 200, data: { orgTagDetails: [{ tagId: 'B', name: '门店乙' }] } } });
    },
    { times: 1 }
  );
  const first = page.waitForRequest(path);
  const modal = await openUploadDialog(page);
  const request = await first;
  const cancel = modal.getByRole('button', { name: /^取\s*消$/ });
  await cancel.click();
  await expect(modal).toHaveCount(0);
  await page.route(path, route => route.fulfill({ json: { code: 500, message: '组织暂不可用' } }), { times: 1 });
  await openUploadDialog(page);
  await expect(page.getByText('组织暂不可用')).toBeVisible();
  await expect(modal.locator('.n-select')).not.toContainText('门店');
  await cancel.click();
  await expect(modal).toHaveCount(0);
  await openUploadDialog(page);
  const select = modal.locator('.n-select');
  await expect(select).toContainText('门店甲');
  release();
  expect(await request.response()).toBeNull();
  await expect(select).toContainText('门店甲');
});

test('他人已公开同内容文件不阻止本人上传', async ({ page }) => {
  await openLibrary(page, 'USER', [shared]);
  await expect(fileRow(page, shared.fileName)).toBeVisible();
  const merged = page.waitForRequest('**/upload/merge', { timeout: 10000 });
  await submitUpload(page);
  expect((await merged).postDataJSON()).toMatchObject({ fileMd5: md5, fileName: mine.fileName });
  // 新文件尚未出现在远端列表中，合并后的首次轮询仍要取回实际用量。
  await expect(fileRow(page, mine.fileName)).toContainText('3 Tokens', { timeout: 10000 });
  await expect(fileRow(page, mine.fileName)).toContainText('门店甲');
  await expect(fileRow(page, shared.fileName)).toContainText('门店乙');
});

test('从上传弹窗重选中断文件时先恢复本人分片进度', async ({ page }) => {
  await openLibrary(page, 'USER', [shared, { ...mine, status: 0 }]);
  await expect(fileRow(page, mine.fileName)).toContainText('上传中断');
  const calls: string[] = [];
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (path.includes('/upload/')) calls.push(path.split('/').pop()!);
  });
  const merged = page.waitForRequest('**/upload/merge', { timeout: 10000 });
  await submitUpload(page);
  await merged;
  expect(calls).toEqual(['status', 'chunk', 'merge']);
});

test('退出登录时取消尚在发送的文件分片', async ({ page }) => {
  await openLibrary(page, 'USER', [shared]);
  let release!: () => void;
  const delayed = new Promise<void>(resolve => {
    release = resolve;
  });
  await page.route('**/upload/chunk', async route => {
    await delayed;
    await route.fallback();
  });
  const chunk = page.waitForRequest('**/upload/chunk');
  await submitUpload(page);
  const request = await chunk;
  await expect(fileRow(page, mine.fileName).getByRole('button', { name: /^删\s*除$/ })).toBeVisible();
  await page.getByRole('button', { name: 'kb-test' }).click();
  await page.getByText('退出登录', { exact: true }).click();
  await page
    .locator('.n-dialog')
    .getByRole('button', { name: /^确\s*认$/ })
    .click();
  await expect(page.getByPlaceholder('请输入用户名')).toBeVisible();
  release();
  expect(await request.response()).toBeNull();
});
