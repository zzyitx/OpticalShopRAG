package com.yizhaoqi.smartpai.controller;

import com.yizhaoqi.smartpai.config.OrgTagAuthorizationFilter;
import com.yizhaoqi.smartpai.service.StoreInventoryService;
import com.yizhaoqi.smartpai.service.StoreOperatorResolver;
import com.yizhaoqi.smartpai.service.StoreSalesBillCsvService;
import com.yizhaoqi.smartpai.service.StoreSalesBillService;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(showSql = false, properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.query.fail_on_pagination_over_collection_fetch=true"
})
@ActiveProfiles("test")
@Import({StoreSalesBillService.class, StoreInventoryService.class})
@Sql(statements = {
        """
        insert into store_sales_bill (id, bill_no, customer_name, customer_phone, purchase_date, created_at) values
          (1, 'A', '甲', '001', '2026-06-30', '2026-06-30 17:00:00'),
          (2, 'B', '乙', '002', '2026-06-30', '2026-06-30 12:00:00'),
          (3, 'C', '甲', '001', '2026-06-30', '2026-06-30 12:00:00'),
          (4, 'D', '乙', '002', '2026-06-30', '2026-06-30 12:00:00'),
          (5, 'E', '甲', '001', '2026-06-29', '2026-07-01 10:00:00');
        """,
        """
        insert into store_sales_bill_item (bill_id, product_sku, product_name_snapshot, quantity) values
          (1, 'S1', '镜框', 1), (1, 'S2', '镜片', 2), (3, 'S3', '镜盒', 1), (5, 'S4', '镜布', 2);
        """
})
class StoreSalesBillListTest {
    private static final String URL = "/api/v1/store/sales-bills";

    @Autowired
    private EntityManager em;
    @Autowired
    private StoreSalesBillService service;

    private MockMvc mvc;
    private Statistics stats;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new StoreSalesBillController(
                service, new StoreSalesBillCsvService(service), new StoreOperatorResolver()))
                .addFilters(new OrgTagAuthorizationFilter()).build();
        stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
    }

    @Test
    void pagesBillsBeforeLoadingTheirItemsAndBreaksTiesAcrossPages() throws Exception {
        mvc.perform(get(URL).param("size", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(0))
                .andExpect(jsonPath("$.data.size").value(3))
                .andExpect(jsonPath("$.data.totalElements").value(5))
                .andExpect(jsonPath("$.data.content[*].id", contains(1, 4, 3)))
                .andExpect(jsonPath("$.data.content[0].items[*].productSku", containsInAnyOrder("S1", "S2")))
                .andExpect(jsonPath("$.data.content[1].items").isEmpty())
                .andExpect(jsonPath("$.data.content[2].items[0].productSku").value("S3"));
        assertEquals(6, stats.getEntityLoadCount(), "只加载本页三张账单和三条明细");
        assertTrue(stats.getPrepareStatementCount() <= 3, "整页至多三次查询，不能逐单读取明细");

        mvc.perform(get(URL).param("page", "1").param("size", "3"))
                .andExpect(jsonPath("$.data.content[*].id", contains(2, 5)))
                .andExpect(jsonPath("$.data.content[1].items[0].productSku").value("S4"));
    }

    @Test
    void boundsPageSizeAndReturnsTheCountEvenBeyondTheLastPage() throws Exception {
        mvc.perform(get(URL).param("page", "2"))
                .andExpect(jsonPath("$.data.size").value(20))
                .andExpect(jsonPath("$.data.totalElements").value(5))
                .andExpect(jsonPath("$.data.content").isEmpty());
        assertEquals(0, stats.getEntityLoadCount(), "空页不加载任何账单或明细");
        mvc.perform(get(URL).param("page", "-1").param("size", "999"))
                .andExpect(jsonPath("$.data.page").value(0))
                .andExpect(jsonPath("$.data.size").value(100))
                .andExpect(jsonPath("$.data.content", hasSize(5)));
    }

    @Test
    void rejectsOffsetsBeyondTheJpaLimitWithoutQueryingBills() throws Exception {
        mvc.perform(get(URL).param("page", "2147483647").param("size", "100"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("STORE_SALES_BILL_PAGE_OUT_OF_RANGE"));
        assertEquals(0, stats.getPrepareStatementCount());
    }

    @Test
    void unpagedClientsAndCustomerHistoryKeepTheirFullArraysWithItems() throws Exception {
        mvc.perform(get(URL))
                .andExpect(jsonPath("$.data[*].id", contains(1, 4, 3, 2, 5)))
                .andExpect(jsonPath("$.data[0].items", hasSize(2)))
                .andExpect(jsonPath("$.data[4].items[0].productSku").value("S4"));
        assertTrue(stats.getPrepareStatementCount() <= 2, "兼容接口也应批量读取明细");
        em.clear();
        mvc.perform(get(URL + "/history").param("customerPhone", "001"))
                .andExpect(jsonPath("$.data[*].id", contains(1, 3, 5)))
                .andExpect(jsonPath("$.data[2].items[0].productSku").value("S4"));
    }
}
