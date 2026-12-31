package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.model.InviteCode;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@Import(InviteCodeService.class)
@Sql(statements = {
        """
        insert into users (id, username, password, role) values
          (1, 'alice', 'unused', 'ADMIN'), (2, 'bob', 'unused', 'ADMIN');
        """,
        """
        insert into invite_codes (id, code, created_by, enabled, max_uses, used_count, created_at, updated_at, expires_at) values
          (1, 'A', 1, false, 1, 0, '2026-01-05', null, null),
          (2, 'B', 1, true,  1, 0, '2026-01-02', null, null),
          (3, 'C', 2, true,  5, 2, '2026-01-06', '2026-01-07 12:30:00', '2026-02-05'),
          (4, 'D', 2, false, 1, 0, '2026-01-01', null, null),
          (5, 'E', 2, false, 1, 0, '2026-01-03', null, null),
          (6, 'F', 1, true,  1, 0, '2026-01-04', null, null);
        """
})
class InviteCodeListTest {
    private final ObjectMapper mapper = new MappingJackson2HttpMessageConverter().getObjectMapper();
    @Autowired private EntityManager em;
    @Autowired private InviteCodeService service;

    @Test
    void listsAllCodesWithCreatorsInDescendingCreationOrder() {
        assertPage(null, 1, 4, 6, 3L, 1L, 6L, 5L);
        assertPage(null, 2, 4, 6, 2L, 4L);
    }

    @Test
    void filtersByStatusBeforePagingWithoutExtraCreatorQueries() {
        assertPage(true, 1, 2, 3, 3L, 6L);
        assertPage(true, 2, 2, 3, 2L);
        assertPage(false, 1, 2, 3, 1L, 5L);
        assertPage(false, 2, 2, 3, 4L);
    }

    private void assertPage(Boolean enabled, int page, int size, long total, Long... expectedIds) {
        // 用原实体的 JSON 校验创建者、时间和空值，清空一级缓存后再单独统计列表查询。
        var expected = Arrays.stream(expectedIds).map(id -> em.find(InviteCode.class, id)).toList();
        var expectedJson = mapper.valueToTree(expected);
        em.clear();
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();

        var result = service.list(enabled, page, size);
        assertThat(result).containsEntry("current", page).containsEntry("size", size)
                .containsEntry("total", total).containsEntry("pages", 2);
        assertEquals(expectedJson, mapper.valueToTree(result.get("records")));
        // 满页另查总数，未满的末页直接由偏移量和记录数推算。
        assertEquals(expectedIds.length == size ? 2 : 1, stats.getPrepareStatementCount());
        assertEquals(0, stats.getEntityLoadCount(), "列表只读取展示字段，不加载邀请码或用户实体");
    }
}
