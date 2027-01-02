<script setup lang="ts">
import { h } from 'vue';
import { NButton, NSpace, NTag } from 'naive-ui';
import type { DataTableColumns, UploadCustomRequestOptions } from 'naive-ui';
import dayjs from 'dayjs';
import {
  fetchCancelStoreInbound,
  fetchCancelStoreOutbound,
  fetchConfirmStoreInbound,
  fetchConfirmStoreOutbound,
  fetchCreateStoreInbound,
  fetchCreateStoreOutbound,
  fetchCreateStoreProduct,
  fetchCreateStoreSalesBill,
  fetchImportStoreSalesBills,
  fetchStoreBillChanges,
  fetchStoreCustomerHistory,
  fetchStoreDashboard,
  fetchStoreInbounds,
  fetchStoreLedgers,
  fetchStoreOutbounds,
  fetchStoreProducts,
  fetchStoreSalesBillTemplate,
  fetchStoreSalesBills,
  fetchStoreStocks,
  fetchUpdateStoreSalesBill
} from '@/service/api';
import type {
  StoreChangeLogView,
  StoreDashboardView,
  StoreImportResult,
  StoreInventoryOrderView,
  StoreLedgerView,
  StoreProductCategory,
  StoreProductUnit,
  StoreProductView,
  StoreSalesBillFields,
  StoreSalesBillItemRequest,
  StoreSalesBillView,
  StoreStockView
} from '@/service/api';

const loading = ref(false);
const authStore = useAuthStore();
const canViewDashboard = computed(() => authStore.hasPermission('store.dashboard.view'));
const canViewProducts = computed(() => authStore.hasPermission('store.product.view'));
const canCreateProduct = computed(() => authStore.hasPermission('store.product.create'));
const canViewInventory = computed(() => authStore.hasPermission('store.inventory.view'));
const canCreateInbound = computed(() => authStore.hasPermission('store.inventory.inbound.create'));
const canCreateOutbound = computed(() => authStore.hasPermission('store.inventory.outbound.create'));
const canViewSalesBills = computed(() => authStore.hasPermission('store.sales-bill.view'));
const canCreateSalesBill = computed(() => authStore.hasPermission('store.sales-bill.create'));
const canUpdateSalesBill = computed(() => authStore.hasPermission('store.sales-bill.update'));
const canImportSalesBills = computed(() => authStore.hasPermission('store.sales-bill.import'));
const canDownloadTemplate = computed(() => authStore.hasPermission('store.sales-bill.template.download'));
// 与下方页签顺序一致，仅有销售查看权限时首屏就需要账单。
const storeTabs = computed(() => {
  const tabs: string[] = [];
  if (canViewProducts.value) tabs.push('products');
  if (canViewInventory.value) tabs.push('inventory', 'inbound', 'outbound');
  if (canViewSalesBills.value) tabs.push('sales-bills', 'customer-history');
  return tabs;
});
const activeTab = ref<string>(initialTab());
const emptyDashboard: StoreDashboardView = {
  productCount: 0,
  riskStockCount: 0,
  todayBillCount: 0,
  todayActualAmount: 0
};
const dashboard = ref(emptyDashboard);
const products = ref<StoreProductView[]>([]);
const stocks = ref<StoreStockView[]>([]);
const bills = ref<StoreSalesBillView[]>([]);
const billPageSize = 20;
const billPage = ref(1);
const billTotal = ref(0);
let legacyBills: StoreSalesBillView[] | null = null;
let billVersion = 0;
const billState = ref<'idle' | 'loading' | 'ready' | 'failed'>('idle');
const loadingVisibleBills = computed(() => activeTab.value === 'sales-bills' && billState.value === 'loading');
let storeVersion = 0;
const inbounds = ref<StoreInventoryOrderView[]>([]);
const outbounds = ref<StoreInventoryOrderView[]>([]);
const ledgers = ref<StoreLedgerView[]>([]);
const customerHistory = ref<StoreSalesBillView[]>([]);
const changeLogs = ref<StoreChangeLogView[]>([]);
const historyPhone = ref('');
let historyVersion = 0;
let changesVersion = 0;
let historyQueried = false;
const editingBillId = ref<number | null>(null);
const savingBill = ref(false);
let salesAccessVersion = 0;
const importFailures = ref<{ id: string; fileName: string; result: StoreImportResult }[]>([]);

const productForm = reactive({
  sku: '',
  name: '',
  category: 'FRAME' as StoreProductCategory,
  unit: 'PIECE' as StoreProductUnit,
  retailPrice: 0
});
const inboundForm = reactive({ productSku: '', quantity: 1, unitPrice: 0, supplier: '' });
const outboundForm = reactive({ productSku: '', quantity: 1, unitPrice: 0, relatedBillNo: '' });

// 编辑时保留未在界面展开的验光数据，只复制可提交字段。新单从同一份默认值重新开始。
function billFields(row: Partial<StoreSalesBillFields>): StoreSalesBillFields {
  return {
    customerName: row.customerName ?? '',
    customerPhone: row.customerPhone ?? '',
    purchaseDate: row.purchaseDate ?? dayjs().format('YYYY-MM-DD'),
    leftMyopiaDegree: row.leftMyopiaDegree ?? null,
    leftAstigmatism: row.leftAstigmatism ?? null,
    leftAxis: row.leftAxis ?? null,
    rightMyopiaDegree: row.rightMyopiaDegree ?? null,
    rightAstigmatism: row.rightAstigmatism ?? null,
    rightAxis: row.rightAxis ?? null,
    pupillaryDistance: row.pupillaryDistance ?? null,
    frameModel: row.frameModel ?? '',
    lensModel: row.lensModel ?? '',
    paymentAmount: row.paymentAmount ?? 0,
    discountAmount: row.discountAmount ?? 0,
    actualAmount: row.actualAmount ?? 0,
    paymentMethod: row.paymentMethod === undefined ? 'CASH' : row.paymentMethod,
    salesperson: row.salesperson ?? '',
    optometrist: row.optometrist ?? '',
    remark: row.remark ?? ''
  };
}

const billForm = ref(billFields({}));
const billItems = ref<StoreSalesBillItemRequest[]>([]);
const autoOutbound = ref(true);
const emptyBillItem = { productSku: '', quantity: 1, unitPrice: 0 };
const billItemForm = ref({ ...emptyBillItem });

const metricCards = computed(() => [
  { label: '商品档案', value: dashboard.value.productCount },
  { label: '库存预警', value: dashboard.value.riskStockCount },
  { label: '今日账单', value: dashboard.value.todayBillCount },
  { label: '今日实收', value: `￥${Number(dashboard.value.todayActualAmount || 0).toFixed(2)}` }
]);
const productOptions = computed(() =>
  products.value
    .filter(item => item.status !== 'DISABLED' && item.status !== 'DELISTED')
    .map(item => ({ label: `${item.sku} - ${item.name}`, value: item.sku }))
);
const categoryOptions = ['FRAME', 'LENS', 'SUNGLASSES', 'CONTACT_LENS', 'CARE_SOLUTION', 'ACCESSORY', 'OTHER'].map(
  value => ({ label: value, value })
);
const unitOptions = ['PIECE', 'PAIR', 'BOX', 'BOTTLE', 'ITEM'].map(value => ({ label: value, value }));
const paymentOptions = ['CASH', 'WECHAT', 'ALIPAY', 'BANK_CARD', 'OTHER'].map(value => ({ label: value, value }));

function orderColumns(kind: 'inbound' | 'outbound'): DataTableColumns<StoreInventoryOrderView> {
  return [
    { title: '单号', key: 'orderNo', minWidth: 180 },
    { title: '状态', key: 'status', width: 100 },
    {
      title: '操作',
      key: 'actions',
      width: 180,
      render: row =>
        row.status === 'DRAFT' && (kind === 'inbound' ? canCreateInbound.value : canCreateOutbound.value)
          ? h(NSpace, {}, () => [
              h(
                NButton,
                { size: 'small', type: 'primary', onClick: () => mutateOrder(kind, row.id, 'confirm') },
                () => '确认'
              ),
              h(NButton, { size: 'small', onClick: () => mutateOrder(kind, row.id, 'cancel') }, () => '取消')
            ])
          : '-'
    }
  ];
}

const productColumns: DataTableColumns<StoreProductView> = [
  { title: 'SKU', key: 'sku', minWidth: 120 },
  { title: '名称', key: 'name', minWidth: 160 },
  { title: '零售价', key: 'retailPrice', width: 90 }
];
const stockColumns: DataTableColumns<StoreStockView> = [
  { title: 'SKU', key: 'productSku', minWidth: 120 },
  { title: '数量', key: 'currentQuantity', width: 80 },
  {
    title: '状态',
    key: 'status',
    width: 100,
    render: row => h(NTag, { type: row.status === 'NORMAL' ? 'success' : 'warning' }, () => row.status)
  }
];
const billColumns: DataTableColumns<StoreSalesBillView> = [
  { title: '单号', key: 'billNo', minWidth: 180 },
  { title: '客户', key: 'customerName', width: 90 },
  { title: '实收', key: 'actualAmount', width: 80 },
  {
    title: '操作',
    key: 'actions',
    width: 160,
    render: row =>
      h(NSpace, {}, () => [
        canUpdateSalesBill.value
          ? h(NButton, { size: 'small', disabled: savingBill.value, onClick: () => editBill(row) }, () => '编辑')
          : null,
        h(NButton, { size: 'small', onClick: () => loadChanges(row) }, () => '修改记录')
      ])
  }
];
const historyColumns: DataTableColumns<StoreSalesBillView> = [
  ...billColumns,
  { title: '成交日期', key: 'purchaseDate', width: 112 },
  { title: '左眼', key: 'leftDegreeDisplay', width: 130 },
  { title: '右眼', key: 'rightDegreeDisplay', width: 130 },
  { title: '瞳距', key: 'pupillaryDistance', width: 72 },
  { title: '镜框', key: 'frameModel', width: 112 },
  { title: '镜片', key: 'lensModel', width: 112 }
];
const ledgerColumns: DataTableColumns<StoreLedgerView> = [
  { title: 'SKU', key: 'productSku', width: 130 },
  { title: '业务单号', key: 'businessOrderNo', minWidth: 180 },
  { title: '变动前', key: 'quantityBefore', width: 80 },
  { title: '变化量', key: 'changeQuantity', width: 80 },
  { title: '变动后', key: 'quantityAfter', width: 80 }
];

function initialTab() {
  return storeTabs.value[0] ?? '';
}

function changeBillPage(page: number) {
  billPage.value = page;
  billState.value = 'idle';
  return loadSalesBills();
}

async function loadSalesBills(): Promise<void> {
  if (!canViewSalesBills.value || activeTab.value !== 'sales-bills') return;
  // 切回销售页时复用在途请求和成功的空列表。失败后允许重试。
  if (billState.value === 'loading' || billState.value === 'ready') return;
  billVersion += 1;
  const version = billVersion;
  const pageIndex = billPage.value - 1;
  billState.value = 'loading';
  // 旧后端忽略分页参数并返回完整数组，翻页直接复用，避免重新下载或漏掉后续账单。
  const { error, data } = legacyBills
    ? { error: null, data: legacyBills }
    : await fetchStoreSalesBills(pageIndex, billPageSize);
  if (version !== billVersion || !canViewSalesBills.value) return;
  if (error || !data) {
    billState.value = 'failed';
    return;
  }
  if (Array.isArray(data)) {
    legacyBills = data;
    billTotal.value = data.length;
    bills.value = data.slice(pageIndex * billPageSize, (pageIndex + 1) * billPageSize);
  } else {
    billTotal.value = data.totalElements;
    bills.value = data.content;
  }
  // 账单总数可能在两次请求间减少。末页消失时回到最后一页，空列表直接回首页。
  const lastPage = Math.ceil(billTotal.value / billPageSize);
  if (!lastPage) billPage.value = 1;
  else if (billPage.value > lastPage) {
    await changeBillPage(lastPage);
    return;
  }
  billState.value = 'ready';
}

// 从客户历史进入编辑也会切换页签。
watch(activeTab, loadSalesBills);

async function loadStoreData() {
  // 刷新或写入成功后旧列表及其在途响应都失效。隐藏的销售页等下次打开再取数。
  storeVersion += 1;
  const version = storeVersion;
  billVersion += 1;
  legacyBills = null;
  billTotal.value = 0;
  bills.value = [];
  billState.value = 'idle';
  const sales = loadSalesBills();
  loading.value = true;
  try {
    const tasks: Promise<void>[] = [];
    if (canViewDashboard.value)
      tasks.push(
        fetchStoreDashboard().then(({ error, data }) => {
          if (version === storeVersion && !error && data) dashboard.value = data;
        })
      );
    if (canViewProducts.value)
      tasks.push(
        fetchStoreProducts().then(({ error, data }) => {
          if (version === storeVersion && !error && data) products.value = data;
        })
      );
    if (canViewInventory.value) {
      tasks.push(
        fetchStoreStocks().then(({ error, data }) => {
          if (version === storeVersion && !error && data) stocks.value = data;
        })
      );
      tasks.push(
        fetchStoreInbounds().then(({ error, data }) => {
          if (version === storeVersion && !error && data) inbounds.value = data;
        })
      );
      tasks.push(
        fetchStoreOutbounds().then(({ error, data }) => {
          if (version === storeVersion && !error && data) outbounds.value = data;
        })
      );
      tasks.push(
        fetchStoreLedgers().then(({ error, data }) => {
          if (version === storeVersion && !error && data) ledgers.value = data;
        })
      );
    }
    if (canViewSalesBills.value && historyQueried) tasks.push(queryHistory());
    await Promise.all(tasks);
  } finally {
    if (version === storeVersion) loading.value = false;
  }
  // 保持保存时的防重提交，切回其他页后工具栏无须等待隐藏的账单列表。
  await sales;
}

async function createProduct() {
  const { error } = await fetchCreateStoreProduct(productForm);
  if (!error) {
    window.$message?.success('商品已保存');
    Object.assign(productForm, { sku: '', name: '', category: 'FRAME', unit: 'PIECE', retailPrice: 0 });
    await loadStoreData();
  }
}

async function createInbound() {
  const { error } = await fetchCreateStoreInbound({
    inboundType: 'PURCHASE',
    supplier: inboundForm.supplier,
    remark: '',
    items: [{ ...inboundForm, productNameSnapshot: '' }]
  });
  if (!error) {
    window.$message?.success('入库草稿已创建');
    await loadStoreData();
  }
}

async function createOutbound() {
  const { error } = await fetchCreateStoreOutbound({
    outboundType: 'OTHER',
    relatedBillNo: outboundForm.relatedBillNo,
    remark: '',
    items: [{ ...outboundForm, productNameSnapshot: '' }]
  });
  if (!error) {
    window.$message?.success('出库草稿已创建');
    await loadStoreData();
  }
}

async function mutateOrder(kind: 'inbound' | 'outbound', id: number, action: 'confirm' | 'cancel') {
  const fn =
    kind === 'inbound'
      ? action === 'confirm'
        ? fetchConfirmStoreInbound
        : fetchCancelStoreInbound
      : action === 'confirm'
        ? fetchConfirmStoreOutbound
        : fetchCancelStoreOutbound;
  const { error } = await fn(id);
  if (!error) await loadStoreData();
}

function addBillItem() {
  const item = billItemForm.value;
  if (editingBillId.value || savingBill.value || !item.productSku || item.quantity <= 0) return;
  const product = products.value.find(candidate => candidate.sku === item.productSku);
  if (!product || product.status === 'DISABLED' || product.status === 'DELISTED') {
    window.$message?.warning('商品已不可用，请重新选择');
    return;
  }
  billItems.value.push({ ...item, productNameSnapshot: product.name });
  billItemForm.value = { ...emptyBillItem };
}

async function saveBill() {
  // 一次新建对应一次出库。请求未完成前禁止重复提交或切换正在编辑的账单。
  if (savingBill.value || billItemForm.value.productSku) return;
  const id = editingBillId.value;
  const access = salesAccessVersion;
  savingBill.value = true;
  try {
    const response = id
      ? await fetchUpdateStoreSalesBill(id, billForm.value)
      : await fetchCreateStoreSalesBill({
          ...billForm.value,
          items: billItems.value,
          autoOutbound: autoOutbound.value
        });
    if (access !== salesAccessVersion || response.error) return;
    window.$message?.success(id ? '账单已修改' : '账单已保存');
    resetBill();
    if (!id) billPage.value = 1;
    await loadStoreData();
  } finally {
    if (access === salesAccessVersion) savingBill.value = false;
  }
}

function editBill(row: StoreSalesBillView) {
  if (savingBill.value) return;
  activeTab.value = 'sales-bills';
  resetBill(row);
}

function resetBill(row?: StoreSalesBillView) {
  editingBillId.value = row?.id ?? null;
  billForm.value = billFields(row ?? {});
  billItems.value = [];
  autoOutbound.value = !row;
  billItemForm.value = { ...emptyBillItem };
}

// 手机号变化时同时清空历史和修改记录，两个接口的迟到响应都不能回填。
function clearHistory() {
  historyVersion += 1;
  changesVersion += 1;
  historyQueried = false;
  customerHistory.value = [];
  changeLogs.value = [];
}

watch(historyPhone, clearHistory, { flush: 'sync' });

async function queryHistory() {
  clearHistory();
  const phone = historyPhone.value.trim();
  if (!phone) return;
  const version = historyVersion;
  historyQueried = true;
  const { error, data } = await fetchStoreCustomerHistory(phone);
  if (version === historyVersion && !error && data) customerHistory.value = data;
}

async function loadChanges(row: StoreSalesBillView) {
  if (activeTab.value !== 'customer-history') {
    activeTab.value = 'customer-history';
    historyPhone.value = row.customerPhone;
    queryHistory();
  }
  changesVersion += 1;
  const version = changesVersion;
  changeLogs.value = [];
  const { error, data } = await fetchStoreBillChanges(row.id);
  if (version === changesVersion && !error && data) changeLogs.value = data;
}

async function downloadTemplate() {
  const { error, data } = await fetchStoreSalesBillTemplate();
  if (error || !data) return;

  const url = URL.createObjectURL(data);
  const link = document.createElement('a');
  link.href = url;
  link.download = 'store-sales-bill-template.xlsx';
  link.click();
  URL.revokeObjectURL(url);
}

async function importBills(options: UploadCustomRequestOptions) {
  const rawFile = options.file.file;
  if (!rawFile) {
    options.onError();
    return;
  }
  // 上传组件每次选文件都会重试所有 pending 项，发请求前必须标记当前文件为上传中。
  options.onProgress({ percent: 0 });
  const formData = new FormData();
  formData.append('file', rawFile);
  const access = salesAccessVersion;
  const { error, data } = await fetchImportStoreSalesBills(formData);
  if (access !== salesAccessVersion || error || !data) {
    options.onError();
    return;
  }
  options.onFinish();
  if (data.failureCount) {
    importFailures.value.push({ id: options.file.id, fileName: rawFile.name, result: data });
  } else {
    window.$message?.success(`${rawFile.name} 导入完成，成功 ${data.successCount} 条`);
  }
  if (data.successCount) {
    billPage.value = 1;
    await loadStoreData();
  }
}

// 路由参数变化会刷新用户资料，但不一定重新挂载经营台。只在身份或实际查看权限变化时失效。
watch(
  [
    () => authStore.sessionVersion,
    () => authStore.userInfo.id,
    canViewSalesBills,
    canViewProducts,
    canViewInventory,
    canViewDashboard
  ],
  ([session, id, sales], [oldSession, oldId, oldSales]) => {
    const accountChanged = session !== oldSession || id !== oldId;
    if (accountChanged || sales !== oldSales) {
      // 旧账号的保存和导入回调不能清空新草稿或带回旧客户信息。
      salesAccessVersion += 1;
      billPage.value = 1;
      savingBill.value = false;
      resetBill();
      if (historyPhone.value) historyPhone.value = '';
      else clearHistory();
      importFailures.value = [];
    }
    if (accountChanged || !canViewDashboard.value) dashboard.value = emptyDashboard;
    if (accountChanged || !canViewProducts.value) products.value = [];
    if (accountChanged || !canViewInventory.value) {
      stocks.value = [];
      inbounds.value = [];
      outbounds.value = [];
      ledgers.value = [];
    }
    // 同账号保留仍可访问的页签。失去当前权限后先切到合法页签，再按新权限请求数据。
    if (accountChanged || !storeTabs.value.includes(activeTab.value)) activeTab.value = initialTab();
    return loadStoreData();
  }
);

onMounted(loadStoreData);
</script>

<template>
  <div class="min-h-500px flex-col-stretch gap-16px overflow-auto">
    <NCard :bordered="false" size="small" class="card-wrapper">
      <div class="store-toolbar">
        <div>
          <h2>眼镜店经营台</h2>
          <p>商品、库存、销售账单与客户配镜历史</p>
        </div>
        <NSpace>
          <NButton v-if="canDownloadTemplate" secondary @click="downloadTemplate">Excel 模板</NButton>
          <NUpload v-if="canImportSalesBills" :show-file-list="false" accept=".xlsx,.csv" :custom-request="importBills">
            <NButton secondary>导入账单</NButton>
          </NUpload>
          <NButton type="primary" :loading="loading || loadingVisibleBills" @click="loadStoreData">刷新</NButton>
        </NSpace>
      </div>
    </NCard>

    <NAlert
      v-for="failure in importFailures"
      :key="failure.id"
      type="warning"
      closable
      :title="`${failure.fileName} 导入成功 ${failure.result.successCount} 条，失败 ${failure.result.failureCount} 条`"
      @close="importFailures = importFailures.filter(item => item.id !== failure.id)"
    >
      <div class="max-h-160px overflow-auto">
        <div v-for="row in failure.result.errors" :key="row.rowNumber">
          第 {{ row.rowNumber }} 行，{{ row.message }}
        </div>
      </div>
    </NAlert>

    <NGrid v-if="canViewDashboard" responsive="screen" cols="1 s:2 m:4" :x-gap="16" :y-gap="16">
      <NGi v-for="item in metricCards" :key="item.label">
        <NCard :bordered="false" size="small" class="card-wrapper">
          <div class="metric-label">{{ item.label }}</div>
          <div class="metric-value">{{ item.value }}</div>
        </NCard>
      </NGi>
    </NGrid>

    <NCard v-if="storeTabs.length" :bordered="false" size="small" class="card-wrapper">
      <NTabs v-model:value="activeTab" type="line" animated>
        <NTabPane v-if="canViewProducts" name="products" tab="商品档案">
          <NGrid v-if="canCreateProduct" responsive="screen" cols="1 s:2 m:3 l:6" :x-gap="8" :y-gap="8">
            <NGi><NInput v-model:value="productForm.sku" placeholder="SKU" /></NGi>
            <NGi><NInput v-model:value="productForm.name" placeholder="名称" /></NGi>
            <NGi><NSelect v-model:value="productForm.category" :options="categoryOptions" /></NGi>
            <NGi><NSelect v-model:value="productForm.unit" :options="unitOptions" /></NGi>
            <NGi><NInputNumber v-model:value="productForm.retailPrice" class="w-full" /></NGi>
            <NGi><NButton type="primary" @click="createProduct">保存商品</NButton></NGi>
          </NGrid>
          <NDataTable class="mt-12px" :columns="productColumns" :data="products" />
        </NTabPane>

        <NTabPane v-if="canViewInventory" name="inventory" tab="库存管理">
          <NGrid responsive="screen" cols="1 l:2" :x-gap="16" :y-gap="16">
            <NGi>
              <NCard title="库存" size="small"><NDataTable :columns="stockColumns" :data="stocks" /></NCard>
            </NGi>
            <NGi>
              <NCard title="库存流水" size="small"><NDataTable :columns="ledgerColumns" :data="ledgers" /></NCard>
            </NGi>
          </NGrid>
        </NTabPane>

        <NTabPane v-if="canViewInventory" name="inbound" tab="入库管理">
          <NSpace v-if="canCreateInbound">
            <NSelect v-model:value="inboundForm.productSku" class="w-220px" :options="productOptions" />
            <NInputNumber v-model:value="inboundForm.quantity" />
            <NInputNumber v-model:value="inboundForm.unitPrice" />
            <NButton type="primary" @click="createInbound">创建入库草稿</NButton>
          </NSpace>
          <NDataTable class="mt-12px" :columns="orderColumns('inbound')" :data="inbounds" />
        </NTabPane>

        <NTabPane v-if="canViewInventory" name="outbound" tab="出库管理">
          <NSpace v-if="canCreateOutbound">
            <NSelect v-model:value="outboundForm.productSku" class="w-220px" :options="productOptions" />
            <NInputNumber v-model:value="outboundForm.quantity" />
            <NInputNumber v-model:value="outboundForm.unitPrice" />
            <NButton type="primary" @click="createOutbound">创建出库草稿</NButton>
          </NSpace>
          <NDataTable class="mt-12px" :columns="orderColumns('outbound')" :data="outbounds" />
        </NTabPane>

        <NTabPane v-if="canViewSalesBills" name="sales-bills" tab="销售账单">
          <NCard
            v-if="editingBillId ? canUpdateSalesBill : canCreateSalesBill"
            :title="editingBillId ? '编辑账单' : '新增销售账单'"
            size="small"
          >
            <NGrid responsive="screen" cols="1 s:2 m:3 l:6" :x-gap="8" :y-gap="8">
              <NGi><NInput v-model:value="billForm.customerName" :disabled="savingBill" placeholder="客户姓名" /></NGi>
              <NGi><NInput v-model:value="billForm.customerPhone" :disabled="savingBill" placeholder="手机号" /></NGi>
              <NGi><NInput v-model:value="billForm.purchaseDate" :disabled="savingBill" placeholder="日期" /></NGi>
              <NGi>
                <NInputNumber
                  v-model:value="billForm.actualAmount"
                  :disabled="savingBill"
                  class="w-full"
                  placeholder="实收"
                />
              </NGi>
              <NGi>
                <NSelect v-model:value="billForm.paymentMethod" :disabled="savingBill" :options="paymentOptions" />
              </NGi>
              <NGi v-if="!editingBillId">
                <NSwitch v-model:value="autoOutbound" :disabled="savingBill">
                  <template #checked>自动出库</template>
                  <template #unchecked>不出库</template>
                </NSwitch>
              </NGi>
            </NGrid>
            <NSpace class="mt-12px">
              <template v-if="!editingBillId">
                <NSelect
                  v-model:value="billItemForm.productSku"
                  clearable
                  class="w-220px"
                  :options="productOptions"
                  :disabled="savingBill"
                />
                <NInputNumber v-model:value="billItemForm.quantity" :min="1" :precision="0" :disabled="savingBill" />
                <NInputNumber v-model:value="billItemForm.unitPrice" :precision="2" :disabled="savingBill" />
                <NButton :disabled="savingBill || !billItemForm.productSku" @click="addBillItem">添加商品明细</NButton>
              </template>
              <NButton
                type="primary"
                :loading="savingBill"
                :disabled="savingBill || Boolean(billItemForm.productSku)"
                @click="saveBill"
              >
                {{ editingBillId ? '保存修改' : '保存账单' }}
              </NButton>
              <NButton v-if="editingBillId" :disabled="savingBill" @click="resetBill()">取消编辑</NButton>
            </NSpace>
            <div class="mt-8px text-12px text-gray">
              <span v-if="editingBillId">编辑账单不调整商品明细与库存。库存变化请使用入库或出库单。</span>
              <span v-else-if="billItemForm.productSku">请先添加商品明细或清除所选商品。</span>
              <span v-else>已添加 {{ billItems.length }} 条商品明细</span>
            </div>
            <NSpace v-for="(item, index) in billItems" :key="index" align="center" class="mt-8px">
              <span>
                {{ item.productSku }} · {{ item.productNameSnapshot }} × {{ item.quantity }}，单价 ￥{{
                  item.unitPrice
                }}
              </span>
              <NButton size="small" :disabled="savingBill" @click="billItems.splice(index, 1)">移除</NButton>
            </NSpace>
          </NCard>
          <NSpace v-if="billTotal > billPageSize" class="mt-12px" align="center" justify="space-between">
            <span>共 {{ billTotal }} 张账单</span>
            <NPagination
              :page="billPage"
              :page-size="billPageSize"
              :item-count="billTotal"
              :page-slot="5"
              @update:page="changeBillPage"
            />
          </NSpace>
          <div v-if="billState === 'loading'" class="mt-12px flex-center" role="status">
            <NSpin size="small" description="正在加载销售账单" />
          </div>
          <NEmpty v-else-if="billState === 'failed'" class="mt-12px" description="销售账单加载失败">
            <template #extra>
              <NButton @click="loadSalesBills">重试</NButton>
            </template>
          </NEmpty>
          <NDataTable v-else class="mt-12px" :columns="billColumns" :data="bills" />
        </NTabPane>

        <NTabPane v-if="canViewSalesBills" name="customer-history" tab="客户历史">
          <NSpace>
            <NInput v-model:value="historyPhone" placeholder="输入手机号" />
            <NButton type="primary" @click="queryHistory">查询</NButton>
          </NSpace>
          <NGrid responsive="screen" cols="1 l:2" :x-gap="16" :y-gap="16" class="mt-12px">
            <NGi>
              <NCard title="客户配镜历史" size="small">
                <NDataTable :columns="historyColumns" :data="customerHistory" :scroll-x="1100" />
              </NCard>
            </NGi>
            <NGi>
              <NCard title="账单修改记录" size="small">
                <NDataTable
                  :columns="[
                    { title: '账单号', key: 'billNo' },
                    { title: '修改前', key: 'beforeSnapshot' },
                    { title: '修改后', key: 'afterSnapshot' }
                  ]"
                  :data="changeLogs"
                />
              </NCard>
            </NGi>
          </NGrid>
        </NTabPane>
      </NTabs>
    </NCard>
    <NCard
      v-else-if="!canViewDashboard && !canImportSalesBills && !canDownloadTemplate"
      :bordered="false"
      size="small"
      class="card-wrapper"
    >
      <NEmpty description="当前账号尚未获得眼镜店经营台权限，请联系管理员在权限中心配置。" />
    </NCard>
  </div>
</template>

<style scoped>
.store-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.store-toolbar h2 {
  margin: 0;
}
.store-toolbar p {
  margin: 4px 0 0;
  color: #64748b;
}
.metric-label {
  color: #64748b;
}
.metric-value {
  margin-top: 8px;
  font-size: 24px;
  font-weight: 700;
}
</style>
