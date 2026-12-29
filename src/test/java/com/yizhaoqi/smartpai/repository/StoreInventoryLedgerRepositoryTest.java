package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreInventoryLedger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

// 与余额快照测试复用同一 JPA 上下文，每个测试的数据仍由事务回滚隔离。
@DataJpaTest(showSql = false)
@ActiveProfiles("test")
class StoreInventoryLedgerRepositoryTest {

    @Autowired
    private StoreInventoryLedgerRepository repository;

    @Test
    void shouldExcludeNextDayMidnightFromHalfOpenDateRange() {
        repository.saveAll(List.of(
                ledger("IN-END-OF-DAY", LocalDateTime.of(2026, 6, 30, 23, 59, 59, 999_999_000)),
                ledger("IN-NEXT-DAY", LocalDateTime.of(2026, 7, 1, 0, 0))
        ));
        repository.flush();

        List<StoreInventoryLedger> result = repository.searchLedgers(
                null,
                null,
                null,
                LocalDateTime.of(2026, 6, 1, 0, 0),
                LocalDateTime.of(2026, 7, 1, 0, 0),
                PageRequest.of(0, 10)
        );

        assertEquals(List.of("IN-END-OF-DAY"), result.stream()
                .map(StoreInventoryLedger::getBusinessOrderNo)
                .toList());
    }

    private StoreInventoryLedger ledger(String orderNo, LocalDateTime operatedAt) {
        StoreInventoryLedger ledger = new StoreInventoryLedger();
        ledger.setProductSku("FRAME-A123");
        ledger.setWarehouseCode("DEFAULT");
        ledger.setChangeType(StoreInventoryLedger.ChangeType.INBOUND);
        ledger.setBusinessOrderNo(orderNo);
        ledger.setQuantityBefore(0);
        ledger.setChangeQuantity(1);
        ledger.setQuantityAfter(1);
        ledger.setOperatedAt(operatedAt);
        ledger.setOperationSource(StoreInventoryLedger.OperationSource.INBOUND_ORDER);
        return ledger;
    }
}
