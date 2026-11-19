# Store 读路径治理实施计划

> **给 agentic workers：** REQUIRED SUB-SKILL: Use `superpowers:subagent-driven-development`（推荐）或 `superpowers:executing-plans` 按任务逐项实施。本计划使用 checkbox（`- [ ]`）跟踪进度。

**目标：** 清除 Store 读路径默认整表读取风险，并让 AI 门店工具返回更明确的来源、记录数、上限和截断信息。

**架构：** 第一轮保持 Controller 响应兼容，仍返回数组；在服务端增加有界查询参数和默认分页上限。AI 查询结果通过扩展 `StoreQueryService.QueryResult` 增加元数据，再由 `AgentToolRegistry.toToolResult` 透传给工具调用方。

**技术栈：** Spring Boot、Spring Data JPA、JUnit 5、Mockito、Vue 3、TypeScript、pnpm。

---

## 文件结构

- 修改：`src/test/java/com/yizhaoqi/smartpai/service/StoreInventoryServiceTest.java`
  - 增加库存、入库单、出库单、流水列表的有界查询测试。
- 修改：`src/test/java/com/yizhaoqi/smartpai/service/StoreQueryServiceTest.java`
  - 增加 `QueryResult` 元数据断言。
- 修改：`src/test/java/com/yizhaoqi/smartpai/service/AgentToolRegistryTest.java`
  - 增加工具结果中 `recordCount`、`limit`、`truncated` 的透传断言。
- 修改：`src/main/java/com/yizhaoqi/smartpai/repository/StoreInboundOrderRepository.java`
  - 增加入库单有界查询。
- 修改：`src/main/java/com/yizhaoqi/smartpai/repository/StoreOutboundOrderRepository.java`
  - 增加出库单有界查询。
- 修改：`src/main/java/com/yizhaoqi/smartpai/repository/StoreInventoryLedgerRepository.java`
  - 复用已有 `searchLedgers`，删除服务层对 `findAll()` 的依赖。
- 修改：`src/main/java/com/yizhaoqi/smartpai/service/StoreInventoryService.java`
  - 新增列表查询 request record、页大小上限、默认上限，以及有界查询实现。
- 修改：`src/main/java/com/yizhaoqi/smartpai/controller/StoreInventoryController.java`
  - 接收可选查询参数并传给服务层，响应仍保持数组。
- 修改：`src/main/java/com/yizhaoqi/smartpai/service/StoreQueryService.java`
  - 扩展 `QueryResult` 元数据，保留销售账单隐私门槛。
- 修改：`src/main/java/com/yizhaoqi/smartpai/service/AgentToolRegistry.java`
  - Store 工具结果透传新元数据。

本轮不修改 `frontend/src/views/store/index.vue`。如果执行时发现 TypeScript 类型必须调整，只允许在 `frontend/src/service/api/store.ts` 给现有函数增加可选 params 参数，不改 UI。

## 任务 1：锁定 StoreInventoryService 有界列表行为

**文件：**
- 修改：`src/test/java/com/yizhaoqi/smartpai/service/StoreInventoryServiceTest.java`

- [ ] **步骤 1：补充 imports**

在现有 imports 中加入：

```java
import com.yizhaoqi.smartpai.model.StoreInventoryLedger;
import org.springframework.data.domain.Pageable;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.eq;
```

- [ ] **步骤 2：新增库存列表使用 Pageable 的失败测试**

添加测试方法：

```java
@Test
void shouldListStocksWithBoundedPageRequest() {
    StoreInventoryStock stock = new StoreInventoryStock();
    stock.setId(10L);
    stock.setProductSku("FRAME-A123");
    stock.setWarehouseCode(StoreInventoryService.DEFAULT_WAREHOUSE_CODE);
    stock.setCurrentQuantity(3);
    stock.setAvailableQuantity(3);
    stock.setSafeStock(5);
    stock.setStatus(StoreInventoryStock.StockStatus.LOW_STOCK);
    when(stockRepository.searchStocks(eq("FRAME-A123"), eq(StoreInventoryStock.StockStatus.LOW_STOCK), eq(false), any(Pageable.class)))
            .thenReturn(List.of(stock));

    List<StoreInventoryService.StockView> result = service.listStocks(
            new StoreInventoryService.StockListQuery("FRAME-A123", StoreInventoryStock.StockStatus.LOW_STOCK, 0, 200)
    );

    assertEquals(1, result.size());
    assertEquals("FRAME-A123", result.get(0).productSku());
    verify(stockRepository).searchStocks(eq("FRAME-A123"), eq(StoreInventoryStock.StockStatus.LOW_STOCK), eq(false), any(Pageable.class));
}
```

- [ ] **步骤 3：新增入库单列表有界查询失败测试**

添加测试方法：

```java
@Test
void shouldListInboundOrdersWithBoundedFilters() {
    StoreInboundOrder order = new StoreInboundOrder();
    order.setId(11L);
    order.setOrderNo("IN-001");
    order.setStatus(StoreInboundOrder.InboundStatus.DRAFT);
    when(inboundOrderRepository.searchOrders(
            eq("IN-001"),
            eq(StoreInboundOrder.InboundStatus.DRAFT),
            eq(LocalDate.of(2026, 6, 1).atStartOfDay()),
            eq(LocalDate.of(2026, 6, 30).atTime(23, 59, 59)),
            any(Pageable.class)
    )).thenReturn(List.of(order));

    List<StoreInventoryService.InboundOrderView> result = service.listInbounds(
            new StoreInventoryService.InboundOrderListQuery(
                    "IN-001",
                    StoreInboundOrder.InboundStatus.DRAFT,
                    LocalDate.of(2026, 6, 1),
                    LocalDate.of(2026, 6, 30),
                    0,
                    200
            )
    );

    assertEquals(1, result.size());
    assertEquals("IN-001", result.get(0).orderNo());
}
```

- [ ] **步骤 4：新增出库单列表有界查询失败测试**

添加测试方法：

```java
@Test
void shouldListOutboundOrdersWithBoundedFilters() {
    StoreOutboundOrder order = new StoreOutboundOrder();
    order.setId(12L);
    order.setOrderNo("OUT-001");
    order.setStatus(StoreOutboundOrder.OutboundStatus.CONFIRMED);
    when(outboundOrderRepository.searchOrders(
            eq("OUT-001"),
            eq(StoreOutboundOrder.OutboundStatus.CONFIRMED),
            eq(LocalDate.of(2026, 6, 1).atStartOfDay()),
            eq(LocalDate.of(2026, 6, 30).atTime(23, 59, 59)),
            any(Pageable.class)
    )).thenReturn(List.of(order));

    List<StoreInventoryService.OutboundOrderView> result = service.listOutbounds(
            new StoreInventoryService.OutboundOrderListQuery(
                    "OUT-001",
                    StoreOutboundOrder.OutboundStatus.CONFIRMED,
                    LocalDate.of(2026, 6, 1),
                    LocalDate.of(2026, 6, 30),
                    0,
                    200
            )
    );

    assertEquals(1, result.size());
    assertEquals("OUT-001", result.get(0).orderNo());
}
```

- [ ] **步骤 5：新增流水列表有界查询失败测试**

添加测试方法：

```java
@Test
void shouldListLedgersWithBoundedFilters() {
    StoreInventoryLedger ledger = new StoreInventoryLedger();
    ledger.setId(13L);
    ledger.setProductSku("FRAME-A123");
    ledger.setBusinessOrderNo("IN-001");
    ledger.setQuantityBefore(0);
    ledger.setChangeQuantity(5);
    ledger.setQuantityAfter(5);
    ledger.setOperationSource(StoreInventoryLedger.OperationSource.INBOUND_ORDER);
    ledger.setOperatedAt(LocalDateTime.of(2026, 6, 8, 10, 0));
    when(ledgerRepository.searchLedgers(
            eq("FRAME-A123"),
            eq("IN-001"),
            eq(StoreInventoryLedger.ChangeType.INBOUND),
            eq(LocalDate.of(2026, 6, 1).atStartOfDay()),
            eq(LocalDate.of(2026, 6, 30).atTime(23, 59, 59)),
            any(Pageable.class)
    )).thenReturn(List.of(ledger));

    List<StoreInventoryService.LedgerView> result = service.listLedgers(
            new StoreInventoryService.LedgerListQuery(
                    "FRAME-A123",
                    "IN-001",
                    StoreInventoryLedger.ChangeType.INBOUND,
                    LocalDate.of(2026, 6, 1),
                    LocalDate.of(2026, 6, 30),
                    0,
                    200
            )
    );

    assertEquals(1, result.size());
    assertEquals("FRAME-A123", result.get(0).productSku());
}
```

- [ ] **步骤 6：运行测试确认失败**

运行：

```bash
mvn -q -Dtest=StoreInventoryServiceTest test
```

预期：编译失败，提示 `StockListQuery`、`InboundOrderListQuery`、`OutboundOrderListQuery`、`LedgerListQuery` 或 repository `searchOrders` 方法尚不存在。

## 任务 2：实现 StoreInventoryService 有界读路径

**文件：**
- 修改：`src/main/java/com/yizhaoqi/smartpai/repository/StoreInboundOrderRepository.java`
- 修改：`src/main/java/com/yizhaoqi/smartpai/repository/StoreOutboundOrderRepository.java`
- 修改：`src/main/java/com/yizhaoqi/smartpai/service/StoreInventoryService.java`

- [ ] **步骤 1：为入库单仓储增加有界查询**

将 `StoreInboundOrderRepository` 更新为：

```java
package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreInboundOrder;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface StoreInboundOrderRepository extends JpaRepository<StoreInboundOrder, Long> {

    Optional<StoreInboundOrder> findByOrderNo(String orderNo);

    @Query("""
            select orders from StoreInboundOrder orders
            where (:orderNo is null or lower(orders.orderNo) = lower(:orderNo))
              and (:status is null or orders.status = :status)
              and (:startAt is null or orders.createdAt >= :startAt)
              and (:endAt is null or orders.createdAt <= :endAt)
            order by orders.createdAt desc, orders.id desc
            """)
    List<StoreInboundOrder> searchOrders(@Param("orderNo") String orderNo,
                                         @Param("status") StoreInboundOrder.InboundStatus status,
                                         @Param("startAt") LocalDateTime startAt,
                                         @Param("endAt") LocalDateTime endAt,
                                         Pageable pageable);
}
```

- [ ] **步骤 2：为出库单仓储增加有界查询**

将 `StoreOutboundOrderRepository` 更新为：

```java
package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreOutboundOrder;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface StoreOutboundOrderRepository extends JpaRepository<StoreOutboundOrder, Long> {

    Optional<StoreOutboundOrder> findByOrderNo(String orderNo);

    @Query("""
            select orders from StoreOutboundOrder orders
            where (:orderNo is null or lower(orders.orderNo) = lower(:orderNo))
              and (:status is null or orders.status = :status)
              and (:startAt is null or orders.createdAt >= :startAt)
              and (:endAt is null or orders.createdAt <= :endAt)
            order by orders.createdAt desc, orders.id desc
            """)
    List<StoreOutboundOrder> searchOrders(@Param("orderNo") String orderNo,
                                          @Param("status") StoreOutboundOrder.OutboundStatus status,
                                          @Param("startAt") LocalDateTime startAt,
                                          @Param("endAt") LocalDateTime endAt,
                                          Pageable pageable);
}
```

- [ ] **步骤 3：补充 StoreInventoryService imports**

在 `StoreInventoryService` 中加入：

```java
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalTime;
```

- [ ] **步骤 4：新增读路径上限常量**

在 `DEFAULT_WAREHOUSE_CODE` 附近加入：

```java
public static final int DEFAULT_LIST_SIZE = 20;
public static final int MAX_LIST_SIZE = 100;
```

- [ ] **步骤 5：替换四个列表方法**

将四个列表方法替换为：

```java
@Transactional(readOnly = true)
public List<StockView> listStocks() {
    return listStocks(new StockListQuery(null, null, 0, DEFAULT_LIST_SIZE));
}

@Transactional(readOnly = true)
public List<StockView> listStocks(StockListQuery query) {
    StockListQuery resolved = query == null ? new StockListQuery(null, null, 0, DEFAULT_LIST_SIZE) : query;
    return stockRepository.searchStocks(
                    trimToNull(resolved.productSku()),
                    resolved.status(),
                    false,
                    pageRequest(resolved.page(), resolved.size())
            ).stream()
            .map(this::toStockView)
            .toList();
}

@Transactional(readOnly = true)
public List<InboundOrderView> listInbounds() {
    return listInbounds(new InboundOrderListQuery(null, null, null, null, 0, DEFAULT_LIST_SIZE));
}

@Transactional(readOnly = true)
public List<InboundOrderView> listInbounds(InboundOrderListQuery query) {
    InboundOrderListQuery resolved = query == null
            ? new InboundOrderListQuery(null, null, null, null, 0, DEFAULT_LIST_SIZE)
            : query;
    return inboundOrderRepository.searchOrders(
                    trimToNull(resolved.orderNo()),
                    resolved.status(),
                    startAt(resolved.startDate()),
                    endAt(resolved.endDate()),
                    pageRequest(resolved.page(), resolved.size())
            ).stream()
            .map(this::toInboundOrderView)
            .toList();
}

@Transactional(readOnly = true)
public List<OutboundOrderView> listOutbounds() {
    return listOutbounds(new OutboundOrderListQuery(null, null, null, null, 0, DEFAULT_LIST_SIZE));
}

@Transactional(readOnly = true)
public List<OutboundOrderView> listOutbounds(OutboundOrderListQuery query) {
    OutboundOrderListQuery resolved = query == null
            ? new OutboundOrderListQuery(null, null, null, null, 0, DEFAULT_LIST_SIZE)
            : query;
    return outboundOrderRepository.searchOrders(
                    trimToNull(resolved.orderNo()),
                    resolved.status(),
                    startAt(resolved.startDate()),
                    endAt(resolved.endDate()),
                    pageRequest(resolved.page(), resolved.size())
            ).stream()
            .map(this::toOutboundOrderView)
            .toList();
}

@Transactional(readOnly = true)
public List<LedgerView> listLedgers(String productSku) {
    return listLedgers(new LedgerListQuery(productSku, null, null, null, null, 0, DEFAULT_LIST_SIZE));
}

@Transactional(readOnly = true)
public List<LedgerView> listLedgers(LedgerListQuery query) {
    LedgerListQuery resolved = query == null
            ? new LedgerListQuery(null, null, null, null, null, 0, DEFAULT_LIST_SIZE)
            : query;
    return ledgerRepository.searchLedgers(
                    trimToNull(resolved.productSku()),
                    trimToNull(resolved.businessOrderNo()),
                    resolved.changeType(),
                    startAt(resolved.startDate()),
                    endAt(resolved.endDate()),
                    pageRequest(resolved.page(), resolved.size())
            ).stream()
            .map(this::toLedgerView)
            .toList();
}
```

- [ ] **步骤 6：新增分页和日期辅助方法**

放在 `generateOrderNo` 前后均可：

```java
private Pageable pageRequest(Integer page, Integer size) {
    int resolvedPage = page == null || page < 0 ? 0 : page;
    int resolvedSize = size == null || size <= 0 ? DEFAULT_LIST_SIZE : Math.min(size, MAX_LIST_SIZE);
    // Store 列表默认有界读取，避免经营台或 AI 工具无意间拉取整表历史数据。
    return PageRequest.of(resolvedPage, resolvedSize);
}

private LocalDateTime startAt(LocalDate date) {
    return date == null ? null : date.atStartOfDay();
}

private LocalDateTime endAt(LocalDate date) {
    return date == null ? null : date.atTime(LocalTime.of(23, 59, 59));
}

private String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
}
```

- [ ] **步骤 7：新增查询 record**

放在现有 view record 附近：

```java
public record StockListQuery(
        String productSku,
        StoreInventoryStock.StockStatus status,
        Integer page,
        Integer size
) {
}

public record InboundOrderListQuery(
        String orderNo,
        StoreInboundOrder.InboundStatus status,
        LocalDate startDate,
        LocalDate endDate,
        Integer page,
        Integer size
) {
}

public record OutboundOrderListQuery(
        String orderNo,
        StoreOutboundOrder.OutboundStatus status,
        LocalDate startDate,
        LocalDate endDate,
        Integer page,
        Integer size
) {
}

public record LedgerListQuery(
        String productSku,
        String businessOrderNo,
        StoreInventoryLedger.ChangeType changeType,
        LocalDate startDate,
        LocalDate endDate,
        Integer page,
        Integer size
) {
}
```

- [ ] **步骤 8：运行 StoreInventoryServiceTest 确认通过**

运行：

```bash
mvn -q -Dtest=StoreInventoryServiceTest test
```

预期：`StoreInventoryServiceTest` 通过。

## 任务 3：Controller 接入可选查询参数且保持数组响应

**文件：**
- 修改：`src/main/java/com/yizhaoqi/smartpai/controller/StoreInventoryController.java`

- [ ] **步骤 1：补充 imports**

加入：

```java
import com.yizhaoqi.smartpai.model.StoreInboundOrder;
import com.yizhaoqi.smartpai.model.StoreInventoryLedger;
import com.yizhaoqi.smartpai.model.StoreInventoryStock;
import com.yizhaoqi.smartpai.model.StoreOutboundOrder;

import java.time.LocalDate;
```

- [ ] **步骤 2：替换四个 GET 方法**

将四个 GET 方法替换为：

```java
@GetMapping("/stocks")
@PreAuthorize("@permissionAuthorization.has(authentication, 'store.inventory.view')")
public ResponseEntity<?> listStocks(@RequestParam(required = false) String productSku,
                                    @RequestParam(required = false) StoreInventoryStock.StockStatus status,
                                    @RequestParam(required = false) Integer page,
                                    @RequestParam(required = false) Integer size) {
    return ResponseEntity.ok(success(storeInventoryService.listStocks(
            new StoreInventoryService.StockListQuery(productSku, status, page, size)
    )));
}

@GetMapping("/inbounds")
@PreAuthorize("@permissionAuthorization.has(authentication, 'store.inventory.view')")
public ResponseEntity<?> listInbounds(@RequestParam(required = false) String orderNo,
                                      @RequestParam(required = false) StoreInboundOrder.InboundStatus status,
                                      @RequestParam(required = false) LocalDate startDate,
                                      @RequestParam(required = false) LocalDate endDate,
                                      @RequestParam(required = false) Integer page,
                                      @RequestParam(required = false) Integer size) {
    return ResponseEntity.ok(success(storeInventoryService.listInbounds(
            new StoreInventoryService.InboundOrderListQuery(orderNo, status, startDate, endDate, page, size)
    )));
}

@GetMapping("/outbounds")
@PreAuthorize("@permissionAuthorization.has(authentication, 'store.inventory.view')")
public ResponseEntity<?> listOutbounds(@RequestParam(required = false) String orderNo,
                                       @RequestParam(required = false) StoreOutboundOrder.OutboundStatus status,
                                       @RequestParam(required = false) LocalDate startDate,
                                       @RequestParam(required = false) LocalDate endDate,
                                       @RequestParam(required = false) Integer page,
                                       @RequestParam(required = false) Integer size) {
    return ResponseEntity.ok(success(storeInventoryService.listOutbounds(
            new StoreInventoryService.OutboundOrderListQuery(orderNo, status, startDate, endDate, page, size)
    )));
}

@GetMapping("/ledgers")
@PreAuthorize("@permissionAuthorization.has(authentication, 'store.inventory.view')")
public ResponseEntity<?> listLedgers(@RequestParam(required = false) String productSku,
                                     @RequestParam(required = false) String businessOrderNo,
                                     @RequestParam(required = false) StoreInventoryLedger.ChangeType changeType,
                                     @RequestParam(required = false) LocalDate startDate,
                                     @RequestParam(required = false) LocalDate endDate,
                                     @RequestParam(required = false) Integer page,
                                     @RequestParam(required = false) Integer size) {
    return ResponseEntity.ok(success(storeInventoryService.listLedgers(
            new StoreInventoryService.LedgerListQuery(
                    productSku,
                    businessOrderNo,
                    changeType,
                    startDate,
                    endDate,
                    page,
                    size
            )
    )));
}
```

- [ ] **步骤 3：编译确认 Controller 参数绑定无误**

运行：

```bash
mvn -q -DskipTests compile
```

预期：编译通过。

## 任务 4：扩展 StoreQueryService.QueryResult 元数据

**文件：**
- 修改：`src/test/java/com/yizhaoqi/smartpai/service/StoreQueryServiceTest.java`
- 修改：`src/main/java/com/yizhaoqi/smartpai/service/StoreQueryService.java`

- [ ] **步骤 1：先给 StoreQueryServiceTest 增加元数据断言**

在 `shouldClampProductLimitAndReturnBusinessSource` 中增加：

```java
assertEquals(1, result.recordCount());
assertEquals(StoreQueryService.MAX_LIMIT, result.limit());
assertFalse(result.truncated());
assertEquals(result.data(), result.records());
```

同时补充静态 import：

```java
import static org.junit.jupiter.api.Assertions.assertFalse;
```

- [ ] **步骤 2：将 StoreQueryService 查询上限常量开放给测试**

把常量可见性调整为：

```java
static final int DEFAULT_LIMIT = 20;
public static final int MAX_LIMIT = 50;
```

- [ ] **步骤 3：替换 result 方法**

将 `result` 方法改为接收 limit：

```java
private <T> QueryResult<T> result(String source,
                                  String sourceLabel,
                                  List<T> records,
                                  int limit,
                                  Function<T, String> formatter) {
    List<T> safeRecords = records == null ? List.of() : records;
    StringBuilder content = new StringBuilder("来源：").append(sourceLabel);
    if (safeRecords.isEmpty()) {
        content.append("\n未查询到记录。");
    } else {
        for (int i = 0; i < safeRecords.size(); i++) {
            content.append("\n").append(i + 1).append(". ").append(formatter.apply(safeRecords.get(i)));
        }
    }
    boolean truncated = !safeRecords.isEmpty() && safeRecords.size() >= limit;
    // 当前不额外执行 count 查询，truncated 表示结果可能被查询上限截断。
    return new QueryResult<>(
            source,
            sourceLabel,
            safeRecords,
            safeRecords,
            content.toString(),
            safeRecords.size(),
            limit,
            truncated
    );
}
```

- [ ] **步骤 4：更新五个查询方法调用**

示例替换：

```java
return result("store_product", "商品档案", products, limit, this::formatProduct);
```

其他四处分别使用：

```java
return result("store_inventory_stock", "实时库存", inventory, limit, this::formatInventory);
return result("store_inventory_ledger", "库存流水", flows, limit, this::formatStockFlow);
return result("store_sales_bill", "销售账单", bills, limit, this::formatSalesBill);
return result("store_business_stats", "门店经营统计", List.of(stats), 1, this::formatStoreStats);
```

- [ ] **步骤 5：替换 QueryResult record**

将 `QueryResult<T>` 改为：

```java
public record QueryResult<T>(
        String source,
        String sourceLabel,
        List<T> data,
        List<T> records,
        String content,
        int recordCount,
        int limit,
        boolean truncated
) {
}
```

- [ ] **步骤 6：运行 StoreQueryServiceTest 确认通过**

运行：

```bash
mvn -q -Dtest=StoreQueryServiceTest test
```

预期：`StoreQueryServiceTest` 通过。

## 任务 5：AgentToolRegistry 透传 AI 工具结果元数据

**文件：**
- 修改：`src/test/java/com/yizhaoqi/smartpai/service/AgentToolRegistryTest.java`
- 修改：`src/main/java/com/yizhaoqi/smartpai/service/AgentToolRegistry.java`

- [ ] **步骤 1：更新 AgentToolRegistryTest 的库存工具结果断言**

将 `shouldExecuteInventoryToolThroughStoreQueryService` 中的 `queryResult` 构造替换为：

```java
StoreQueryService.QueryResult<StoreQueryService.InventoryView> queryResult =
        new StoreQueryService.QueryResult<>(
                "store_inventory_stock",
                "实时库存",
                List.of(),
                List.of(),
                "来源：实时库存\n未查询到记录。",
                0,
                10,
                false
        );
```

将该测试中的内容断言替换为：

```java
assertEquals("query_inventory", result.toolName());
assertEquals("来源：实时库存\n未查询到记录。", result.content());
assertEquals("store_inventory_stock", result.data().get("source"));
assertEquals("实时库存", result.data().get("sourceLabel"));
assertEquals(List.of(), result.data().get("records"));
assertEquals(0, result.data().get("recordCount"));
assertEquals(10, result.data().get("limit"));
assertEquals(false, result.data().get("truncated"));
verify(storeQueryService).queryInventory(any(StoreQueryService.InventoryQuery.class));
```

- [ ] **步骤 2：更新 toToolResult**

将 `toToolResult` 改为：

```java
private ToolExecutionResult toToolResult(String toolName, StoreQueryService.QueryResult<?> result) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("source", result.source());
    data.put("sourceLabel", result.sourceLabel());
    data.put("records", result.records());
    data.put("recordCount", result.recordCount());
    data.put("limit", result.limit());
    data.put("truncated", result.truncated());
    return new ToolExecutionResult(toolName, true, result.content(), data);
}
```

- [ ] **步骤 3：运行 AgentToolRegistryTest 确认通过**

运行：

```bash
mvn -q -Dtest=AgentToolRegistryTest test
```

预期：`AgentToolRegistryTest` 通过。

## 任务 6：回归验证与工作树检查

**文件：**
- 不新增业务文件。

- [ ] **步骤 1：运行 Store 定向回归**

运行：

```bash
mvn -q -Dtest=StoreInventoryServiceTest,StoreQueryServiceTest,AgentToolRegistryTest test
```

预期：三个测试类全部通过。

- [ ] **步骤 2：运行后端编译**

运行：

```bash
mvn -q -DskipTests compile
```

预期：编译通过。

- [ ] **步骤 3：如果前端文件被改动，运行 typecheck**

仅当 `frontend/src/service/api/store.ts` 或 `frontend/src/views/store/index.vue` 被修改时运行：

```bash
cd frontend && pnpm typecheck
```

预期：typecheck 通过。

- [ ] **步骤 4：检查 diff 范围**

运行：

```bash
git -c safe.directory=D:/ideaProject/PaiSmart diff --stat
git -c safe.directory=D:/ideaProject/PaiSmart diff --cached --stat
```

预期：未暂存区只包含本轮相关代码变更和用户原本存在的本地改动；暂存区为空，除非执行者正在准备提交。

- [ ] **步骤 5：记录验证结论**

最终回复中必须区分：

- Store 定向测试结果。
- 后端编译结果。
- 前端 typecheck 是否运行，以及未运行原因。
- 是否做了浏览器验证；若未做，说明本轮没有启动本地运行态或页面未运行。
