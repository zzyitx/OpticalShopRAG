import { Buffer } from 'node:buffer';
import process from 'node:process';
import type { Page, Route } from '@playwright/test';
import { expect, test } from '@playwright/test';

test.use({
  baseURL: 'http://127.0.0.1:9527',
  channel: process.env.PLAYWRIGHT_CHANNEL,
  timezoneId: 'Asia/Shanghai',
  viewport: { width: 1600, height: 1000 }
});

const billListUrl = /\/store\/sales-bills(?:\?.*)?$/;

const bill = {
  id: 1,
  billNo: '模拟单甲',
  customerName: '客户甲',
  customerPhone: '001',
  purchaseDate: '2026-12-10',
  leftDegreeDisplay: '左眼模拟值',
  rightDegreeDisplay: '右眼模拟值',
  leftMyopiaDegree: 350,
  rightAxis: 80,
  pupillaryDistance: 60,
  lensModel: '镜片甲',
  actualAmount: 35,
  paymentMethod: 'ALIPAY',
  items: []
};

function respond(route: Route, data: unknown) {
  return route.fulfill({ json: { code: 200, data } });
}

function holdResponse() {
  let release!: () => void;
  const pending = new Promise<void>(resolve => {
    release = resolve;
  });
  return { pending, release };
}

test.beforeEach(async ({ page }) => {
  await page.addInitScript(() => {
    if (!location.hash.startsWith('#/login')) localStorage.setItem('PaiSmart_token', JSON.stringify('form-test'));
  });
  await page.routeWebSocket('**/proxy-ws/**', socket => socket.onMessage(() => socket.send('pong')));
  await page.route(/^https:\/\/api\.(iconify\.design|simplesvg\.com|unisvg\.com)\//, route => {
    const url = new URL(route.request().url());
    const prefix = url.pathname.slice(1).replace('.json', '');
    return route.fulfill({ json: { prefix, icons: {}, not_found: url.searchParams.get('icons')?.split(',') } });
  });
  // 所有业务请求均在浏览器内返回虚构数据，包括新建账单、出库和保存授权。
  await page.route('**/proxy-default/**', route => {
    const { pathname, searchParams } = new URL(route.request().url());
    if (pathname.endsWith('/users/me')) {
      return respond(route, { id: 42, username: 'form-test', role: 'ADMIN', permissions: ['*'], orgTags: [] });
    }
    if (pathname.endsWith('/admin/users')) {
      return respond(route, [
        { id: 11, username: '用户甲', role: 'USER' },
        { id: 22, username: '用户乙', role: 'USER' },
        { id: 33, username: '管理员', role: 'ADMIN' }
      ]);
    }
    if (pathname.endsWith('/store/products')) {
      return respond(route, [
        { sku: 'S1', name: '测试镜片', status: 'ENABLED' },
        { sku: 'S2', name: '已停用', status: 'DISABLED' }
      ]);
    }
    if (pathname.endsWith('/store/sales-bills') && route.request().method() === 'GET') return respond(route, [bill]);
    if (pathname.endsWith('/store/sales-bills/history')) {
      const other = { ...bill, id: 2, billNo: '模拟单乙', customerName: '客户乙', customerPhone: '002' };
      return respond(route, [searchParams.get('customerPhone') === '001' ? bill : other]);
    }
    return respond(route, []);
  });
});

test.afterEach(async ({ page }) => {
  expect(await page.pageErrors()).toEqual([]);
  const errors = (await page.consoleMessages()).filter(message => message.type() === 'error');
  expect(errors.map(message => message.text())).toEqual([]);
});

async function withLegacyLogin(page: Page) {
  await page.addInitScript(() =>
    localStorage.setItem('PaiSmart_rememberedLogin', JSON.stringify({ userName: 'priorUser', password: 'fake-old' }))
  );
}

function rememberedLogin(page: Page) {
  return page.evaluate(() => JSON.parse(localStorage.getItem('PaiSmart_rememberedLogin') || 'null'));
}

test('已登录会话打开业务页也会清除旧版存储中的密码', async ({ page }) => {
  await withLegacyLogin(page);
  await openSales(page);
  expect(await rememberedLogin(page)).toEqual({ userName: 'priorUser' });
});

test('记住用户名不回填旧密码，取消勾选立即清除，重新登录只保留账号', async ({ page }) => {
  await withLegacyLogin(page);
  await page.route('**/users/login', route => respond(route, { token: 'form-test', refreshToken: 'mock-refresh' }));
  await page.goto('/#/login', { waitUntil: 'domcontentloaded' });
  const username = page.getByPlaceholder('请输入用户名');
  const password = page.getByPlaceholder('请输入密码', { exact: true });
  await expect(username).toHaveValue('priorUser');
  await expect(password).toHaveValue('');
  const checkbox = page.getByText('记住用户名', { exact: true });
  await checkbox.click();
  expect(await rememberedLogin(page)).toBeNull();
  await checkbox.click();
  await username.fill('nextUser');
  await password.fill('Mock12345');
  const request = page.waitForRequest('**/users/login');
  await page.getByRole('button', { name: '登录账号' }).click();
  expect((await request).postDataJSON()).toMatchObject({ username: 'nextUser', password: 'Mock12345' });
  await expect.poll(() => rememberedLogin(page)).toEqual({ userName: 'nextUser' });
  expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toContain('Mock12345');
});

async function selectUser(page: Page, label: string) {
  await page.locator('.n-tab-pane:visible .n-base-selection').first().click();
  await page.locator('.n-base-select-option').getByText(label, { exact: true }).click();
}

test('用户授权只允许提交当前用户的已加载详情，保存和刷新都以服务端为准', async ({ page }) => {
  const delay = holdResponse();
  const userA = { userId: 11, roleIds: [101], overrides: [], orgTags: 'A', primaryOrg: 'A' };
  const userB = { userId: 22, roleIds: [102], overrides: [], orgTags: 'B', primaryOrg: 'B' };
  await page.route('**/admin/permissions/users/11', route => respond(route, userA));
  await page.route('**/admin/permissions/users/22', async route => {
    await delay.pending;
    const orgTags = route.request().method() === 'PUT' ? '保存后的组织' : userB.orgTags;
    const overrides =
      route.request().method() === 'PUT' ? [{ permissionCode: 'store.product.view', effect: 'DENY' }] : [];
    await respond(route, { ...userB, orgTags, overrides });
  });
  await page.goto('/#/permission-center', { waitUntil: 'domcontentloaded' });
  await page.getByText('用户授权', { exact: true }).click();
  const org = page.getByPlaceholder('多个标签使用英文逗号分隔');
  const save = page.getByRole('button', { name: '保存用户授权' });
  await selectUser(page, '用户甲 (USER)');
  await expect(org).toHaveValue('A');
  await selectUser(page, '用户乙 (USER)');
  await expect(save).toBeDisabled();
  await expect(org).toHaveValue('');
  delay.release();
  await expect(org).toHaveValue('B');
  const sent = page.waitForRequest('**/admin/permissions/users/22');
  await save.click();
  expect((await sent).postDataJSON()).toMatchObject({ roleIds: [102], orgTags: ['B'], primaryOrg: 'B' });
  await expect(org).toHaveValue('保存后的组织');
  const savedAgain = page.waitForRequest('**/admin/permissions/users/22');
  await save.click();
  expect((await savedAgain).postDataJSON()).toMatchObject({ grants: [], denies: ['store.product.view'] });
  userB.orgTags = '刷新后的组织';
  await page.getByRole('button', { name: /^刷\s*新$/ }).click();
  await expect(org).toHaveValue('刷新后的组织');
  await selectUser(page, '管理员 (ADMIN)');
  await expect(save).toBeDisabled();
});

test('迟到的授权详情不能覆盖后选用户，读取失败时不能保存', async ({ page }) => {
  const delay = holdResponse();
  await page.route('**/admin/permissions/users/11', async route => {
    await delay.pending;
    await respond(route, { userId: 11, roleIds: [1], overrides: [], orgTags: '旧组织' });
  });
  await page.route('**/admin/permissions/users/22', route =>
    respond(route, { userId: 22, roleIds: [2], overrides: [], orgTags: '新组织' })
  );
  await page.goto('/#/permission-center', { waitUntil: 'domcontentloaded' });
  await page.getByText('用户授权', { exact: true }).click();
  const first = page.waitForResponse('**/admin/permissions/users/11');
  await selectUser(page, '用户甲 (USER)');
  await selectUser(page, '用户乙 (USER)');
  const org = page.getByPlaceholder('多个标签使用英文逗号分隔');
  await expect(org).toHaveValue('新组织');
  delay.release();
  await (await first).finished();
  await page.route('**/admin/permissions/users/11', route =>
    route.fulfill({ json: { code: 500, message: '授权读取失败' } })
  );
  const sent = page.waitForRequest('**/admin/permissions/users/22');
  await page.getByRole('button', { name: '保存用户授权' }).click();
  expect((await sent).postDataJSON()).toMatchObject({ roleIds: [2], orgTags: ['新组织'] });
  await selectUser(page, '用户甲 (USER)');
  await expect(page.getByText('授权读取失败')).toBeVisible();
  await expect(org).toHaveValue('');
  await expect(page.getByRole('button', { name: '保存用户授权' })).toBeDisabled();
});

async function openSales(page: Page) {
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await page.getByText('销售账单', { exact: true }).click();
  await expect(page.getByPlaceholder('客户姓名')).toBeVisible();
}

const sampleBills = Array.from({ length: 41 }, (_, i) => ({ ...bill, id: i + 1, billNo: `分页单${i + 1}` }));

function billPage(page: number, totalElements = sampleBills.length) {
  const content = sampleBills.slice(page * 20, Math.min((page + 1) * 20, totalElements));
  return { page, size: 20, totalElements, content };
}

test('销售账单按页查询，迟到的第二页不能覆盖末页，末页可编辑', async ({ page }) => {
  const delay = holdResponse();
  const pages: string[] = [];
  await page.route(billListUrl, async route => {
    const { search, searchParams } = new URL(route.request().url());
    pages.push(search);
    const requested = Number(searchParams.get('page'));
    if (requested === 1) await delay.pending;
    await respond(route, billPage(requested));
  });
  await openSales(page);
  await expect.poll(() => pages).toEqual(['?page=0&size=20']);
  await expect(page.getByText('分页单20', { exact: true })).toBeVisible();
  await expect(page.getByText('分页单21', { exact: true })).toHaveCount(0);
  const pager = page.locator('.n-pagination');
  await pager.getByText('2', { exact: true }).click();
  await expect(page.getByText('正在加载销售账单')).toBeVisible();
  await pager.getByText('3', { exact: true }).click();
  await expect(page.getByText('分页单41')).toBeVisible();
  const late = page.waitForResponse(billListUrl);
  delay.release();
  await (await late).finished();
  await page.getByRole('button', { name: /^编\s*辑$/ }).click();
  const sent = page.waitForRequest('**/store/sales-bills/41');
  await page.getByRole('button', { name: '保存修改' }).click();
  expect((await sent).method()).toBe('PUT');
  await expect(page.getByText('分页单41')).toBeVisible();
  expect(pages).toEqual(['?page=0&size=20', '?page=1&size=20', '?page=2&size=20', '?page=2&size=20']);
});

test('仅销售权限翻页失败重试原页，超出末页后自动回到有效页', async ({ page }) => {
  await page.route('**/users/me', route =>
    respond(route, { id: 11, username: '查账', role: 'USER', permissions: ['store.sales-bill.view'] })
  );
  const pages: number[] = [];
  await page.route(billListUrl, route => {
    const requested = Number(new URL(route.request().url()).searchParams.get('page'));
    pages.push(requested);
    if (pages.length === 2) return route.fulfill({ json: { code: 500, message: '翻页失败' } });
    return respond(route, billPage(requested, pages.length >= 3 ? 21 : 41));
  });
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await page.locator('.n-pagination').getByText('3', { exact: true }).click();
  await expect(page.getByText('销售账单加载失败')).toBeVisible();
  await page.getByRole('button', { name: /^重\s*试$/ }).click();
  await expect(page.getByText('分页单21')).toBeVisible();
  await expect(page.getByText('分页单41')).toHaveCount(0);
  expect(pages).toEqual([0, 2, 2, 1]);
});

test('旧服务返回完整数组时可本地翻到最后一单，导入成功后从首页重新取数', async ({ page }) => {
  let calls = 0;
  await page.route(billListUrl, route => {
    calls += 1;
    return respond(route, calls === 1 ? sampleBills : [bill]);
  });
  await page.route('**/store/sales-bills/import', route =>
    respond(route, { successCount: 1, failureCount: 0, errors: [] })
  );
  await openSales(page);
  await expect(page.getByText('分页单1', { exact: true })).toBeVisible();
  await expect(page.getByText('分页单41')).toHaveCount(0);
  await page.locator('.n-pagination').getByText('3', { exact: true }).click();
  await expect(page.getByText('分页单41')).toBeVisible();
  expect(calls).toBe(1);
  await page
    .locator('input[type="file"]')
    .setInputFiles({ name: 'a.csv', mimeType: 'text/csv', buffer: Buffer.from('A') });
  await expect(page.getByText(bill.billNo)).toBeVisible();
  await expect(page.locator('.n-pagination')).toHaveCount(0);
  expect(calls).toBe(2);
});

test('旧服务刷新后末页消失时复用刚收到的完整数组', async ({ page }) => {
  let calls = 0;
  await page.route(billListUrl, route => {
    calls += 1;
    return respond(route, calls === 1 ? sampleBills : [bill]);
  });
  await openSales(page);
  await page.locator('.n-pagination').getByText('3', { exact: true }).click();
  await expect(page.getByText('分页单41')).toBeVisible();
  await page.getByRole('button', { name: /^刷\s*新$/ }).click();
  await expect(page.getByText(bill.billNo)).toBeVisible();
  expect(calls).toBe(2);
});

test('商品和库存不预取账单，首次销售加载中来回切页只请求一次，空列表也可复用', async ({ page }) => {
  const delay = holdResponse();
  let calls = 0;
  await page.route(billListUrl, async route => {
    calls += 1;
    await delay.pending;
    await respond(route, []);
  });
  await page.route('**/store/dashboard/summary', route =>
    respond(route, { productCount: 2, riskStockCount: 0, todayBillCount: 3, todayActualAmount: 99 })
  );
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('测试镜片')).toBeVisible();
  await expect(page.getByText('￥99.00')).toBeVisible();
  await page.getByText('库存管理', { exact: true }).click();
  await expect(page.getByText('库存流水', { exact: true })).toBeVisible();
  expect(calls).toBe(0);
  const sales = page.getByText('销售账单', { exact: true });
  const history = page.getByText('客户历史', { exact: true });
  const emptyBills = page
    .locator('.n-tab-pane')
    .filter({ has: page.getByPlaceholder('客户姓名') })
    .getByText('无数据');
  await sales.click();
  await expect(page.getByText('正在加载销售账单')).toBeVisible();
  await history.click();
  await expect(page.getByPlaceholder('输入手机号')).toBeVisible();
  await sales.click();
  await expect(page.getByText('正在加载销售账单')).toBeVisible();
  delay.release();
  await expect(emptyBills).toBeVisible();
  await history.click();
  await expect(page.getByPlaceholder('输入手机号')).toBeVisible();
  await sales.click();
  await expect(emptyBills).toBeVisible();
  expect(calls).toBe(1);
});

test('无商品权限时优先显示库存，进入销售后才加载账单', async ({ page }) => {
  await page.route('**/users/me', route =>
    respond(route, {
      id: 11,
      username: '库存',
      role: 'USER',
      permissions: ['store.inventory.view', 'store.sales-bill.view']
    })
  );
  let calls = 0;
  await page.route(billListUrl, route => {
    calls += 1;
    return respond(route, [bill]);
  });
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('库存流水', { exact: true })).toBeVisible();
  expect(calls).toBe(0);
  await page.getByText('销售账单', { exact: true }).click();
  await expect(page.getByText(bill.billNo)).toBeVisible();
  expect(calls).toBe(1);
});

test('仅有销售查看权时默认加载账单，失败可重试，刷新重新取数', async ({ page }) => {
  await page.route('**/users/me', route =>
    respond(route, { id: 11, username: '查账', role: 'USER', permissions: ['store.sales-bill.view'] })
  );
  let calls = 0;
  await page.route(billListUrl, route => {
    calls += 1;
    if (calls === 1) return route.fulfill({ json: { code: 500, message: '读取失败' } });
    return respond(route, [{ ...bill, billNo: `刷新单${calls}` }]);
  });
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('读取失败')).toBeVisible();
  await page.getByRole('button', { name: /^重\s*试$/ }).click();
  await expect(page.getByText('刷新单2')).toBeVisible();
  await page.getByRole('button', { name: /^刷\s*新$/ }).click();
  await expect(page.getByText('刷新单3')).toBeVisible();
});

test('在其他页导入后重新打开销售才更新列表，较早的账单响应不能覆盖导入结果', async ({ page }) => {
  const delay = holdResponse();
  let calls = 0;
  await page.route(billListUrl, async route => {
    calls += 1;
    if (calls === 1) {
      await delay.pending;
      return respond(route, [bill]);
    }
    return respond(route, [{ ...bill, billNo: '已导入单' }]);
  });
  await page.route('**/store/sales-bills/import', route =>
    respond(route, { successCount: 1, failureCount: 0, errors: [] })
  );
  await openSales(page);
  await expect.poll(() => calls).toBe(1);
  const refresh = page.locator('.store-toolbar').getByRole('button', { name: /刷\s*新/ });
  await expect(refresh).toHaveClass(/n-button--loading/);
  await page.locator('.n-tabs-tab').getByText('商品档案', { exact: true }).click();
  await expect(page.getByText('测试镜片')).toBeVisible();
  await expect(refresh).not.toHaveClass(/n-button--loading/);
  const refreshed = page.waitForResponse('**/store/products');
  await page
    .locator('input[type="file"]')
    .setInputFiles({ name: 'a.csv', mimeType: 'text/csv', buffer: Buffer.from('A') });
  await (await refreshed).finished();
  expect(calls).toBe(1);
  await page.getByText('销售账单', { exact: true }).click();
  await expect(page.getByText('已导入单')).toBeVisible();
  const late = page.waitForResponse(billListUrl);
  delay.release();
  await (await late).finished();
  await page.getByText('客户历史', { exact: true }).click();
  await page.getByText('销售账单', { exact: true }).click();
  await expect(page.getByText('已导入单')).toBeVisible();
  expect(calls).toBe(2);
});

test('保存后等待新的列表，首次加载的旧响应不能提前结束等待', async ({ page }) => {
  const old = holdResponse();
  const fresh = holdResponse();
  let calls = 0;
  await page.route(billListUrl, async route => {
    if (route.request().method() !== 'GET') return route.fallback();
    calls += 1;
    const first = calls === 1;
    await (first ? old : fresh).pending;
    return respond(route, [{ ...bill, billNo: first ? '旧单' : '新单' }]);
  });
  await openSales(page);
  await expect.poll(() => calls).toBe(1);
  const save = page.getByRole('button', { name: '保存账单' });
  await save.click();
  await expect.poll(() => calls).toBe(2);
  const late = page.waitForResponse(billListUrl);
  old.release();
  await (await late).finished();
  await expect(page.getByText('正在加载销售账单')).toBeVisible();
  await expect(page.getByText('旧单')).toHaveCount(0);
  await expect(save).toBeDisabled();
  fresh.release();
  await expect(page.getByText('新单')).toBeVisible();
  await expect(save).toBeEnabled();
});

for (const action of ['取消编辑', '保存修改']) {
  test(`${action}后新账单不带旧客户的验光、付款和单据信息`, async ({ page }) => {
    await page.clock.setFixedTime(new Date('2026-12-26T23:00:00Z'));
    await openSales(page);
    await page.getByRole('button', { name: /^编\s*辑$/ }).click();
    const edit = action === '保存修改' ? page.waitForRequest('**/store/sales-bills/1') : null;
    await page.getByRole('button', { name: action }).click();
    if (edit) {
      const update = (await edit).postDataJSON();
      expect(update).toMatchObject({
        leftMyopiaDegree: 350,
        rightAxis: 80,
        pupillaryDistance: 60,
        paymentMethod: 'ALIPAY'
      });
      expect(update).not.toHaveProperty('items');
      expect(update).not.toHaveProperty('autoOutbound');
    }
    await expect(page.getByPlaceholder('客户姓名')).toHaveValue('');
    await page.getByPlaceholder('客户姓名').fill('客户乙');
    await page.getByPlaceholder('手机号', { exact: true }).fill('002');
    const sent = page.waitForRequest(req => req.method() === 'POST' && req.url().endsWith('/store/sales-bills'));
    await page.getByRole('button', { name: '保存账单' }).click();
    const body = (await sent).postDataJSON();
    expect(body).toMatchObject({
      customerName: '客户乙',
      customerPhone: '002',
      paymentMethod: 'CASH',
      purchaseDate: '2026-12-27',
      leftMyopiaDegree: null,
      rightAxis: null,
      pupillaryDistance: null,
      items: []
    });
    expect(body).not.toHaveProperty('id');
    expect(body).not.toHaveProperty('billNo');
  });
}

test('含出库明细的销售账单双击保存只发送一次请求', async ({ page }) => {
  const delay = holdResponse();
  const posts: unknown[] = [];
  await page.route(billListUrl, async route => {
    if (route.request().method() === 'GET') return route.fallback();
    posts.push(route.request().postDataJSON());
    await delay.pending;
    return respond(route, {});
  });
  await openSales(page);
  await page.getByPlaceholder('客户姓名').fill('客户乙');
  await page.getByPlaceholder('手机号', { exact: true }).fill('002');
  await page.locator('.n-tab-pane:visible .n-base-selection').last().click();
  await page.getByText('S1 - 测试镜片', { exact: true }).click();
  await page.getByRole('button', { name: '添加商品明细' }).click();
  const save = page.getByRole('button', { name: '保存账单' });
  await save.dblclick();
  await expect(save).toBeDisabled();
  delay.release();
  await expect(page.getByPlaceholder('客户姓名')).toHaveValue('');
  expect(posts).toEqual([
    expect.objectContaining({ autoOutbound: true, items: [expect.objectContaining({ productSku: 'S1' })] })
  ]);
});

test('导入 A 时再选 B 不得重发 A，显示行级错误', async ({ page }) => {
  const delay = holdResponse();
  const files: string[] = [];
  await page.route('**/store/sales-bills/import', async route => {
    const name = route
      .request()
      .postDataBuffer()
      ?.toString()
      .match(/filename="(.*?)"/)?.[1];
    files.push(name || '');
    if (name === 'A.csv') await delay.pending;
    return respond(route, { successCount: 2, failureCount: 1, errors: [{ rowNumber: 4, message: '日期格式错误' }] });
  });
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  const input = page.locator('input[type="file"]');
  async function upload(name: string) {
    await input.setInputFiles({ name, mimeType: 'text/csv', buffer: Buffer.from('mock') });
    await expect.poll(() => files).toContain(name);
  }
  await upload('A.csv');
  await upload('B.csv');
  delay.release();
  expect(files).toEqual(['A.csv', 'B.csv']);
  await expect(page.getByText(/第 4 行.*日期格式错误/).first()).toBeVisible();
});

test('销售明细不能漏交选中的商品，可以移除误加的商品', async ({ page }) => {
  await openSales(page);
  const sku = page.locator('.n-tab-pane:visible .n-base-selection').last();
  await sku.click();
  await expect(page.getByText('S1 - 测试镜片')).toBeVisible();
  await expect(page.getByText('S2 - 已停用')).toHaveCount(0);
  await page.getByText('S1 - 测试镜片').click();
  const save = page.getByRole('button', { name: '保存账单' });
  await expect(save).toBeDisabled();
  await page.getByRole('button', { name: '添加商品明细' }).click();
  await expect(save).toBeEnabled();
  await page.getByRole('button', { name: /^移\s*除$/ }).click();
  await expect(page.getByText('已添加 0 条商品明细')).toBeVisible();
});

test('只读门店用户可以查账但无法录入商品和销售明细', async ({ page }) => {
  await page.route('**/users/me', route =>
    respond(route, {
      id: 11,
      username: '只读',
      role: 'USER',
      permissions: ['store.product.view', 'store.sales-bill.view']
    })
  );
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await expect(page.getByText('测试镜片')).toBeVisible();
  await expect(page.getByPlaceholder('SKU', { exact: true })).toHaveCount(0);
  await page.getByText('销售账单', { exact: true }).click();
  await expect(page.getByText('客户甲')).toBeVisible();
  await expect(page.getByRole('button', { name: '添加商品明细' })).toHaveCount(0);
});

test('只有模板下载权限时不提示缺少经营台权限', async ({ page }) => {
  await page.route('**/users/me', route =>
    respond(route, { id: 11, username: '模板', role: 'USER', permissions: ['store.sales-bill.template.download'] })
  );
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await expect(page.getByRole('button', { name: 'Excel 模板' })).toBeVisible();
  await expect(page.getByText(/尚未获得眼镜店经营台权限/)).toHaveCount(0);
  expect((await page.requests()).filter(request => billListUrl.test(request.url()))).toHaveLength(0);
});

// 同一路由的参数变化会刷新用户资料，同时保留当前经营台实例。
async function openStoreWithPermissions(page: Page, permissions: string[]) {
  let account = { id: 11, username: '门店用户', role: 'USER', permissions };
  await page.route('**/users/me', route => respond(route, account));
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  return async (name: string, rights: string[], id = account.id) => {
    account = { ...account, id, username: name, permissions: rights };
    await page.evaluate(value => {
      location.hash = `#/store?user=${value}`;
    }, name);
    await expect(page.getByRole('button', { name })).toBeVisible();
  };
}

test('销售加载中撤权后返回商品页，迟到的响应不妨碍重新授权后查账', async ({ page }) => {
  const delay = holdResponse();
  const list = /\/store\/sales-bills(?:\?.*)?$/;
  let calls = 0;
  await page.route(list, async route => {
    calls += 1;
    const first = calls === 1;
    if (first) await delay.pending;
    return respond(route, [{ ...bill, billNo: first ? '旧授权账单' : '新授权账单' }]);
  });
  const rights = ['store.product.view', 'store.inventory.view'];
  const withSales = [...rights, 'store.sales-bill.view'];
  const change = await openStoreWithPermissions(page, withSales);
  const sales = page.getByText('销售账单', { exact: true });
  await sales.click();
  await expect.poll(() => calls).toBe(1);
  await change('撤销销售', rights);
  await expect(sales).toHaveCount(0);
  const late = page.waitForResponse(list);
  delay.release();
  await (await late).finished();
  await expect(page.getByText('测试镜片')).toBeVisible();
  await expect(page.locator('.store-toolbar .n-button--loading')).toHaveCount(0);
  await change('恢复销售', withSales);
  expect(calls).toBe(1);
  await sales.click();
  await expect(page.getByText('新授权账单')).toBeVisible();
  expect(calls).toBe(2);
});

test('从第二页重新获得销售权限或更换账号时回到第一页，改昵称保留页码', async ({ page }) => {
  const pages: string[] = [];
  await page.route(billListUrl, route => {
    const requested = new URL(route.request().url()).searchParams.get('page');
    pages.push(requested ?? '');
    return respond(route, billPage(Number(requested)));
  });
  const rights = ['store.sales-bill.view'];
  const change = await openStoreWithPermissions(page, rights);
  const second = page.locator('.n-pagination').getByText('2', { exact: true });
  const firstBill = page.getByText('分页单1', { exact: true });
  const secondPageBill = page.getByText('分页单21', { exact: true });
  await second.click();
  await expect(secondPageBill).toBeVisible();
  await change('仅修改昵称', rights);
  await expect(secondPageBill).toBeVisible();
  expect(pages).toEqual(['0', '1']);

  await change('暂停销售', ['store.dashboard.view']);
  await expect(page.getByText('销售账单', { exact: true })).toHaveCount(0);
  await change('再次授权', rights);
  await expect.poll(() => pages).toEqual(['0', '1', '0']);
  await expect(firstBill).toBeVisible();
  await second.click();
  await expect(secondPageBill).toBeVisible();
  await change('切换查账人', rights, 22);
  await expect.poll(() => pages).toEqual(['0', '1', '0', '1', '0']);
  await expect(firstBill).toBeVisible();
  await expect(secondPageBill).toHaveCount(0);
});

test('销售权限恢复和更换账号都会重取账单，清除旧客户资料', async ({ page }) => {
  let calls = 0;
  await page.route(/\/store\/sales-bills(?:\?.*)?$/, route => {
    calls += 1;
    return respond(route, [{ ...bill, billNo: `门店账单${calls}`, customerName: '另一客户' }]);
  });
  const rights = ['store.sales-bill.view', 'store.sales-bill.update'];
  const change = await openStoreWithPermissions(page, rights);
  await expect(page.getByText('门店账单1')).toBeVisible();
  await page.getByRole('button', { name: '修改记录' }).click();
  await page
    .getByRole('row')
    .filter({ hasText: '客户甲' })
    .getByRole('button', { name: /^编\s*辑$/ })
    .click();
  await expect(page.getByPlaceholder('客户姓名')).toHaveValue('客户甲');
  await change('停止查账', ['store.dashboard.view']);
  await expect(page.getByText('销售账单', { exact: true })).toHaveCount(0);
  await change('重新查账', rights);
  await expect(page.getByText('门店账单2')).toBeVisible();
  await expect(page.getByPlaceholder('客户姓名')).toHaveCount(0);
  await page.getByText('客户历史', { exact: true }).click();
  await expect(page.getByPlaceholder('输入手机号')).toHaveValue('');
  await expect(page.getByText('客户甲')).toHaveCount(0);
  await page.getByText('销售账单', { exact: true }).click();
  await expect(page.getByText('门店账单2')).toBeVisible();
  await change('只改昵称', rights);
  expect(calls).toBe(2);
  await change('另一账号', rights, 22);
  await expect(page.getByText('门店账单3')).toBeVisible();
  expect(calls).toBe(3);
});

test('换账号后可以立即录入，旧账号的保存结果不能重置新草稿', async ({ page }) => {
  const delay = holdResponse();
  await page.route('**/store/sales-bills', async route => {
    if (route.request().method() !== 'POST') return route.fallback();
    await delay.pending;
    return respond(route, {});
  });
  const rights = ['store.sales-bill.view', 'store.sales-bill.create'];
  const change = await openStoreWithPermissions(page, rights);
  const customer = page.getByPlaceholder('客户姓名');
  await customer.fill('甲账号草稿');
  const saving = page.waitForRequest(req => req.method() === 'POST' && req.url().endsWith('/store/sales-bills'));
  await page.getByRole('button', { name: '保存账单' }).click();
  const request = await saving;
  await change('新账号', rights, 22);
  await expect(customer).toBeEnabled();
  await expect(customer).toHaveValue('');
  await customer.fill('乙账号草稿');
  const late = page.waitForResponse(response => response.request() === request);
  delay.release();
  await (await late).finished();
  await page.getByText('客户历史', { exact: true }).click();
  await page.getByText('销售账单', { exact: true }).click();
  await expect(customer).toHaveValue('乙账号草稿');
});

test('客户历史切换后不再显示旧客户的修改记录，编辑自动转到销售页', async ({ page }) => {
  await page.route('**/store/sales-bills/1/changes', route =>
    respond(route, [{ billId: 1, billNo: '模拟单甲', beforeSnapshot: '甲修改前', afterSnapshot: '甲修改后' }])
  );
  await page.goto('/#/store', { waitUntil: 'domcontentloaded' });
  await page.getByText('客户历史', { exact: true }).click();
  const phone = page.getByPlaceholder('输入手机号');
  const search = page.getByRole('button', { name: /^查\s*询$/ });
  await phone.fill('001');
  await search.click();
  await page.getByRole('button', { name: '修改记录' }).click();
  await expect(page.getByText('甲修改前')).toBeVisible();
  await phone.fill('002');
  await search.click();
  await expect(page.getByText('客户乙')).toBeVisible();
  await expect(page.getByText('甲修改前')).toHaveCount(0);
  await expect(page.getByText('左眼模拟值', { exact: false })).toBeVisible();
  await page.getByRole('button', { name: /^编\s*辑$/ }).click();
  await expect(page.getByPlaceholder('客户姓名')).toHaveValue('客户乙');
  await expect(page.getByText(bill.billNo)).toBeVisible();
});

test('在销售页查修改记录会切到客户历史，迟到的快照不会显示在新客户名下', async ({ page }) => {
  const delay = holdResponse();
  await page.route('**/store/sales-bills/1/changes', async route => {
    await delay.pending;
    await respond(route, [{ billId: 1, billNo: '模拟单甲', beforeSnapshot: '过期快照' }]);
  });
  await openSales(page);
  const response = page.waitForResponse('**/store/sales-bills/1/changes');
  await page.getByRole('button', { name: '修改记录' }).click();
  const phone = page.getByPlaceholder('输入手机号');
  await expect(phone).toHaveValue('001');
  await phone.fill('002');
  await page.getByRole('button', { name: /^查\s*询$/ }).click();
  await expect(page.getByText('客户乙')).toBeVisible();
  delay.release();
  await (await response).finished();
  await expect(page.getByText('过期快照')).toHaveCount(0);
});
