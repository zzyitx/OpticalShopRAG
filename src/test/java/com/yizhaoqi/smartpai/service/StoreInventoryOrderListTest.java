package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.StoreInboundOrder.InboundStatus;
import com.yizhaoqi.smartpai.model.StoreOutboundOrder.OutboundStatus;
import com.yizhaoqi.smartpai.service.StoreInventoryService.InboundOrderListQuery;
import com.yizhaoqi.smartpai.service.StoreInventoryService.InboundOrderView;
import com.yizhaoqi.smartpai.service.StoreInventoryService.OutboundOrderListQuery;
import com.yizhaoqi.smartpai.service.StoreInventoryService.OutboundOrderView;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@Import(StoreInventoryService.class)
class StoreInventoryOrderListTest {

    private static final LocalDate DAY = LocalDate.of(2026, 6, 30);

    @Autowired
    private EntityManager em;
    @Autowired
    private StoreInventoryService service;

    // 直接写入固定创建时间，覆盖同一时刻的 ID 倒序及日期区间两端，避免依赖自动时间戳。
    @Test
    @Sql(statements = {
            """
            insert into store_inbound_order (id, order_no, inbound_type, status, created_at) values
              (1, 'IN-1', 'PURCHASE', 'CONFIRMED', '2026-06-30 17:00:00'),
              (2, 'IN-2', 'PURCHASE', 'DRAFT',     '2026-06-30 00:00:00'),
              (3, 'IN-3', 'PURCHASE', 'CANCELLED', '2026-06-30 00:00:00'),
              (4, 'IN-4', 'PURCHASE', 'DRAFT',     '2026-07-01 00:00:00'),
              (5, 'IN-10', 'PURCHASE', 'DRAFT',    '2026-06-29 23:59:59');
            """,
            """
            insert into store_inbound_item (order_id, product_sku, product_name_snapshot, quantity) values
              (1, 'A', '镜框', 1), (1, 'B', '镜片', 2), (2, 'A', '镜框', 1), (3, 'A', '镜框', 1);
            """
    })
    void inboundListKeepsFiltersAndPageOrderWithoutLoadingItems() {
        var confirmed = new InboundOrderView(1L, "IN-1", InboundStatus.CONFIRMED);
        var draft = new InboundOrderView(2L, "IN-2", InboundStatus.DRAFT);
        var cancelled = new InboundOrderView(3L, "IN-3", InboundStatus.CANCELLED);
        assertEquals(List.of(cancelled),
                service.listInbounds(new InboundOrderListQuery(null, null, DAY, DAY, 1, 1)));
        assertEquals(List.of(draft),
                service.listInbounds(new InboundOrderListQuery(null, InboundStatus.DRAFT, DAY, DAY, 0, 10)));
        assertEquals(List.of(confirmed),
                service.listInbounds(new InboundOrderListQuery(" in-1 ", null, null, null, 0, 10)));

        Statistics stats = startCounting();
        assertEquals(List.of(confirmed, cancelled, draft),
                service.listInbounds(new InboundOrderListQuery(null, null, DAY, DAY, 0, 10)));
        assertSingleProjection(stats);
    }

    @Test
    @Sql(statements = {
            """
            insert into store_outbound_order (id, order_no, outbound_type, status, created_at) values
              (1, 'OUT-1', 'SALE', 'CONFIRMED', '2026-06-30 17:00:00'),
              (2, 'OUT-2', 'SALE', 'DRAFT',     '2026-06-30 00:00:00'),
              (3, 'OUT-3', 'SALE', 'CANCELLED', '2026-06-30 00:00:00'),
              (4, 'OUT-4', 'SALE', 'DRAFT',     '2026-07-01 00:00:00'),
              (5, 'OUT-10', 'SALE', 'DRAFT',    '2026-06-29 23:59:59');
            """,
            """
            insert into store_outbound_item (order_id, product_sku, product_name_snapshot, quantity) values
              (1, 'A', '镜框', 1), (1, 'B', '镜片', 2), (2, 'A', '镜框', 1), (3, 'A', '镜框', 1);
            """
    })
    void outboundListKeepsFiltersAndPageOrderWithoutLoadingItems() {
        var confirmed = new OutboundOrderView(1L, "OUT-1", OutboundStatus.CONFIRMED);
        var draft = new OutboundOrderView(2L, "OUT-2", OutboundStatus.DRAFT);
        var cancelled = new OutboundOrderView(3L, "OUT-3", OutboundStatus.CANCELLED);
        assertEquals(List.of(cancelled),
                service.listOutbounds(new OutboundOrderListQuery(null, null, DAY, DAY, 1, 1)));
        assertEquals(List.of(draft),
                service.listOutbounds(new OutboundOrderListQuery(null, OutboundStatus.DRAFT, DAY, DAY, 0, 10)));
        assertEquals(List.of(confirmed),
                service.listOutbounds(new OutboundOrderListQuery(" out-1 ", null, null, null, 0, 10)));

        Statistics stats = startCounting();
        assertEquals(List.of(confirmed, cancelled, draft),
                service.listOutbounds(new OutboundOrderListQuery(null, null, DAY, DAY, 0, 10)));
        assertSingleProjection(stats);
    }

    private Statistics startCounting() {
        em.flush();
        em.clear();
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }

    private void assertSingleProjection(Statistics stats) {
        assertAll(
                () -> assertEquals(1, stats.getPrepareStatementCount(), "列表 SQL 条数"),
                () -> assertEquals(0, stats.getEntityLoadCount(), "订单及明细实体加载数"),
                () -> assertEquals(0, stats.getCollectionLoadCount(), "明细集合加载数")
        );
    }
}
