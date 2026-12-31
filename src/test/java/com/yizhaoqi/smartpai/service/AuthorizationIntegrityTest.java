package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.AppAuthProperties;
import com.yizhaoqi.smartpai.config.PermissionCatalogInitializer;
import com.yizhaoqi.smartpai.controller.PermissionAdminController;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.BusinessRole;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.model.UserBusinessRole;
import com.yizhaoqi.smartpai.model.UserPermissionOverride;
import com.yizhaoqi.smartpai.repository.BusinessRoleRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.RolePermissionRepository;
import com.yizhaoqi.smartpai.repository.UserBusinessRoleRepository;
import com.yizhaoqi.smartpai.repository.UserPermissionOverrideRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@Import({PermissionAdminController.class, PermissionService.class, UserService.class, PermissionCatalogInitializer.class, InviteCodeService.class})
class AuthorizationIntegrityTest {
    @Autowired private PermissionAdminController controller;
    @Autowired private PermissionCatalogInitializer initializer;
    @Autowired private UserService userService;
    @Autowired private PermissionService permissions;
    @Autowired private OrganizationTagRepository tags;
    @Autowired private FileUploadRepository files;
    @Autowired private UserRepository users;
    @Autowired private BusinessRoleRepository roles;
    @Autowired private RolePermissionRepository rolePermissions;
    @Autowired private UserBusinessRoleRepository assignments;
    @Autowired private UserPermissionOverrideRepository overrides;
    @MockitoBean private AppAuthProperties authProperties;
    @Autowired private InviteCodeService inviteCodes;
    @Autowired private EntityManager entityManager;
    @MockitoBean private UsageQuotaService quotas;
    @MockitoBean private OrgTagCacheService cache;

    @Test
    void orphanedMembershipDoesNotAllowDeletingAnOrganizationWithFiles() {
        User admin = createUser(User.Role.ADMIN);
        createTeam(admin);
        FileUpload file = new FileUpload();
        file.setUserId(admin.getId().toString());
        file.setFileMd5("a".repeat(32));
        file.setOrgTag("TEAM");
        files.saveAndFlush(file);

        CustomException conflict = assertThrows(CustomException.class,
                () -> userService.deleteOrganizationTag("TEAM", admin.getUsername()));

        assertThat(conflict.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(tags.existsByTagId("TEAM")).isTrue();
        verifyNoInteractions(cache);
    }

    @Test
    void primaryOrganizationAloneIsAReference() {
        User admin = createUser(User.Role.ADMIN);
        createTeam(admin);
        admin.setPrimaryOrg("TEAM");
        users.saveAndFlush(admin);
        CustomException conflict = assertThrows(CustomException.class,
                () -> userService.deleteOrganizationTag("TEAM", admin.getUsername()));
        assertThat(conflict.getStatus()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void repeatedAuthorizationPreservesExactlyOneAssignmentAndExplicitDenials() {
        User member = createUser(User.Role.USER);
        createTeam(member);
        Long roleId = createRole();
        var request = new PermissionAdminController.UserAuthorizationRequest(
                List.of(roleId), Set.of("rag.chat.use"), Set.of("store.product.view"), List.of("TEAM"), "TEAM");
        controller.updateRolePermissions(roleId, new PermissionAdminController.PermissionCodesRequest(
                Set.of("store.product.view", "store.inventory.view")));
        controller.updateUserAuthorization(member.getId(), request);
        var saved = controller.updateUserAuthorization(member.getId(), request);
        assertThat(assignments.findRoleIdsByUserId(member.getId())).containsExactly(roleId);
        assertThat(permissions.getEffectivePermissions(member))
                .containsExactlyInAnyOrder("rag.chat.use", "store.inventory.view");
        var expected = Map.of("userId", member.getId(), "roleIds", List.of(roleId),
                "overrides", overrides.findByUserId(member.getId()),
                "effectivePermissions", Set.of("rag.chat.use", "store.inventory.view"),
                "orgTags", "TEAM", "primaryOrg", "TEAM");
        assertThat(((Map<?, ?>) saved.getBody()).get("data")).isEqualTo(expected);
        assertThat(readDetails(member, 4)).isEqualTo(expected);
    }

    @Test
    void detailsReflectPermissionAndRoleRemovalWithoutSharingGrantsAcrossUsers() {
        User member = createUser(User.Role.USER);
        User other = createUser("other", User.Role.USER);
        Long roleId = createRole();
        controller.updateRolePermissions(roleId, new PermissionAdminController.PermissionCodesRequest(
                Set.of("store.product.view")));
        controller.updateUserAuthorization(member.getId(), new PermissionAdminController.UserAuthorizationRequest(
                List.of(roleId), Set.of("store.inventory.view"), Set.of(), List.of(), null));
        assertThat(readDetails(member, 4).get("effectivePermissions"))
                .isEqualTo(Set.of("store.product.view", "store.inventory.view"));
        assertThat(readDetails(other, 3).get("effectivePermissions"))
                .isEqualTo(PermissionService.DEFAULT_USER_PERMISSIONS);

        controller.updateRolePermissions(roleId, new PermissionAdminController.PermissionCodesRequest(Set.of()));
        assertThat(readDetails(member, 4).get("effectivePermissions")).isEqualTo(Set.of("store.inventory.view"));
        assertThat(permissions.hasPermission(member, "store.product.view")).isFalse();

        controller.updateUserAuthorization(member.getId(), new PermissionAdminController.UserAuthorizationRequest(
                List.of(), Set.of(), Set.of(), List.of(), null));
        assertThat(readDetails(member, 3).get("effectivePermissions"))
                .isEqualTo(PermissionService.DEFAULT_USER_PERMISSIONS);
        assertThat(permissions.hasPermission(member, "store.inventory.view")).isFalse();
    }

    @Test
    void adminDetailsIncludeAssignmentsAndOverridesButSkipRolePermissions() {
        User admin = createUser(User.Role.ADMIN);
        UserBusinessRole assignment = new UserBusinessRole();
        assignment.setUserId(admin.getId());
        assignment.setRoleId(createRole());
        assignments.save(assignment);
        UserPermissionOverride deny = new UserPermissionOverride();
        deny.setUserId(admin.getId());
        deny.setPermissionCode("rag.chat.use");
        deny.setEffect(UserPermissionOverride.Effect.DENY);
        overrides.save(deny);

        assertThat(readDetails(admin, 3)).isEqualTo(Map.of("userId", admin.getId(),
                "roleIds", List.of(assignment.getRoleId()), "overrides", List.of(deny),
                "effectivePermissions", Set.of("*"), "orgTags", "", "primaryOrg", ""));
    }

    private Map<?, ?> readDetails(User user, int expectedStatements) {
        // 排除测试数据写入和一级缓存命中，计入用户查询以及角色、覆盖和必要的角色权限查询。
        entityManager.flush();
        entityManager.clear();
        var stats = entityManager.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        var response = controller.userAuthorization(user.getId());
        assertThat(stats.getPrepareStatementCount()).isEqualTo(expectedStatements);
        return (Map<?, ?>) ((Map<?, ?>) response.getBody()).get("data");
    }

    @Test
    void replacingAnUnchangedRolePermissionDoesNotViolateItsUniqueKey() {
        Long roleId = createRole();
        var request = new PermissionAdminController.PermissionCodesRequest(Set.of("store.product.view"));
        controller.updateRolePermissions(roleId, request);
        controller.updateRolePermissions(roleId, request);
        assertThat(rolePermissions.findByRoleId(roleId)).hasSize(1);
    }

    @Test
    void initializationLeavesExplicitCustomRolesAlone() {
        User member = createUser(User.Role.USER);
        UserBusinessRole assignment = new UserBusinessRole();
        assignment.setUserId(member.getId());
        assignment.setRoleId(createRole());
        assignments.saveAndFlush(assignment);
        initializer.run();
        assertThat(assignments.findRoleIdsByUserId(member.getId())).containsExactly(assignment.getRoleId());
    }

    @Test
    void authorizationCannotSetAnUnassignedPrimaryOrganization() {
        User member = createUser(User.Role.USER);
        createTeam(member);
        var request = new PermissionAdminController.UserAuthorizationRequest(
                List.of(), Set.of(), Set.of(), List.of("TEAM"), "OTHER");
        assertThrows(CustomException.class, () -> controller.updateUserAuthorization(member.getId(), request));
        verifyNoInteractions(cache);
    }

    @Test
    void editingAnInviteLocksTheSameRowAsRedemptionUntilCommit() {
        User admin = createUser(User.Role.ADMIN);
        var invite = inviteCodes.createInviteCode(admin.getUsername(), "INVITE", 1, null);
        entityManager.flush();
        entityManager.clear();

        var edited = inviteCodes.update(invite.getId(), "member", "EDITED", 2, null);
        assertThat(entityManager.getLockMode(edited)).isEqualTo(LockModeType.PESSIMISTIC_WRITE);
        assertThat(edited.getUsedCount()).isZero();
    }

    private Long createRole() {
        BusinessRole role = new BusinessRole();
        role.setCode("custom");
        role.setName("门店");
        return roles.saveAndFlush(role).getId();
    }

    private void createTeam(User creator) {
        OrganizationTag tag = new OrganizationTag();
        tag.setTagId("TEAM");
        tag.setName("门店");
        tag.setCreatedBy(creator);
        tags.saveAndFlush(tag);
    }

    private User createUser(User.Role role) {
        return createUser("member", role);
    }

    private User createUser(String username, User.Role role) {
        User user = new User();
        user.setUsername(username);
        user.setPassword("unused");
        user.setRole(role);
        return users.saveAndFlush(user);
    }
}
