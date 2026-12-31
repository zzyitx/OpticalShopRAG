package com.yizhaoqi.smartpai.controller;

import com.yizhaoqi.smartpai.config.SecurityConfig;
import com.yizhaoqi.smartpai.security.InternalOcrAuthorizationManager;
import com.yizhaoqi.smartpai.service.CustomUserDetailsService;
import com.yizhaoqi.smartpai.service.OrgTagCacheService;
import com.yizhaoqi.smartpai.service.PermissionService;
import com.yizhaoqi.smartpai.service.UserService;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.AutoConfigureDataJpa;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(PermissionAdminController.class)
@AutoConfigureDataJpa
@AutoConfigureTestDatabase
@Transactional
@ActiveProfiles("test")
@Import({PermissionService.class, SecurityConfig.class, InternalOcrAuthorizationManager.class})
class PermissionRoleListTest {
    private static final String PATH = "/api/v1/admin/permissions/roles";

    @TestConfiguration(proxyBeanMethods = false)
    static class Queries implements HibernatePropertiesCustomizer {
        final List<String> sql = new ArrayList<>();

        @Override
        public void customize(Map<String, Object> properties) {
            properties.put(AvailableSettings.STATEMENT_INSPECTOR, (StatementInspector) statement -> {
                sql.add(statement);
                return statement;
            });
        }
    }

    @MockitoBean JwtUtils jwt;
    @MockitoBean CustomUserDetailsService users;
    @MockitoBean OrgTagCacheService cache;
    @MockitoBean UserService userService;
    @Autowired Queries queries;
    @Autowired MockMvc mvc;

    @BeforeEach
    void setUp() {
        queries.sql.clear();
    }

    @Test
    void onlyAdminsCanListRoles() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isForbidden());
        mvc.perform(get(PATH).with(user("member").roles("USER"))).andExpect(status().isForbidden());
        assertThat(queries.sql).isEmpty();
    }

    @Test
    void emptyListSkipsPermissionLookup() throws Exception {
        mvc.perform(get(PATH).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        assertThat(queries.sql).singleElement().asString().contains(" from business_roles ");
    }

    @Test
    @Sql(statements = {
            """
            insert into business_roles (id, code, name, active, system_role) values
              (7, 'SYS', '门店', true, true), (14, 'CUSTOM', '门店', false, false), (23, 'EMPTY', '空', true, false);
            """,
            """
            insert into role_permissions (role_id, permission_code) values
              (7, 'store.view'), (14, 'rag.use'), (7, 'rag.use'), (99, 'orphan');
            """
    })
    void keepsRoleOrderAndSharedCodesWithOneTwoColumnPermissionLookup() throws Exception {
        mvc.perform(get(PATH).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"code":200,"message":"success","data":[
                          {"id":7,"code":"SYS","name":"门店","active":true,"systemRole":true,"permissionCodes":["rag.use","store.view"]},
                          {"id":14,"code":"CUSTOM","name":"门店","active":false,"systemRole":false,"permissionCodes":["rag.use"]},
                          {"id":23,"code":"EMPTY","name":"空","active":true,"systemRole":false,"permissionCodes":[]}
                        ]}
                        """, JsonCompareMode.STRICT));

        assertThat(queries.sql).hasSize(2);
        String permissions = queries.sql.get(1);
        assertThat(permissions).contains(" from role_permissions ", "role_id in ");
        assertThat(permissions.split(" from ")[0].split(",")).hasSize(2)
                .anyMatch(column -> column.endsWith(".role_id")).anyMatch(column -> column.endsWith(".permission_code"));
    }

    @Test
    @Sql(statements = {
            """
            insert into business_roles (id, code, name, active, system_role)
            select x, concat('r', x), '角色', true, false from system_range(1, 501);
            """,
            "insert into role_permissions (role_id, permission_code) values (500, 'a'), (501, 'b')"
    })
    void batchesLargeListsWithoutDroppingTheLastRole() throws Exception {
        mvc.perform(get(PATH).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(501))
                .andExpect(jsonPath("$.data[499].permissionCodes[0]").value("a"))
                .andExpect(jsonPath("$.data[500].permissionCodes[0]").value("b"));
        assertThat(queries.sql.size()).isEqualTo(3);
        assertThat(queries.sql.get(1).chars().filter(c -> c == '?').count()).isEqualTo(500);
        assertThat(queries.sql.get(2).chars().filter(c -> c == '?').count()).isOne();
    }
}
