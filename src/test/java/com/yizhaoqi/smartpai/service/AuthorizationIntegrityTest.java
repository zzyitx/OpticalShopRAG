package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.AppAuthProperties;
import com.yizhaoqi.smartpai.config.PermissionCatalogInitializer;
import com.yizhaoqi.smartpai.controller.PermissionAdminController;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.BusinessRole;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.RolePermission;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.model.UserBusinessRole;
import com.yizhaoqi.smartpai.repository.BusinessRoleRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.RolePermissionRepository;
import com.yizhaoqi.smartpai.repository.UserBusinessRoleRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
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
        controller.updateUserAuthorization(member.getId(), request);
        controller.updateUserAuthorization(member.getId(), request);
        assertThat(assignments.findRoleIdsByUserId(member.getId())).containsExactly(roleId);
        assertThat(permissions.getEffectivePermissions(member)).containsExactly("rag.chat.use");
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
        Long roleId = createRole();
        assign(member, roleId);
        initializer.run();
        assertThat(assignments.findRoleIdsByUserId(member.getId())).containsExactly(roleId);
    }

    @Test
    void initializationOnlyBackfillsUnassignedMembersAndRestoresMissingDefaultPermissions() {
        initializer.run();
        Long defaultId = roles.findByCode(PermissionCatalogInitializer.DEFAULT_RAG_ROLE).orElseThrow().getId();
        rolePermissions.delete(rolePermissions.findByRoleId(defaultId).get(0));
        User admin = createUser("admin", User.Role.ADMIN);
        User member = createUser("new", User.Role.USER);
        User restricted = createUser("restricted", User.Role.USER);
        Long inactiveId = createRole();
        roles.findById(inactiveId).orElseThrow().setActive(false);
        assign(restricted, inactiveId);

        initializer.run();
        initializer.run();

        assertThat(assignments.findRoleIdsByUserId(admin.getId())).isEmpty();
        assertThat(assignments.findRoleIdsByUserId(member.getId())).containsExactly(defaultId);
        assertThat(assignments.findRoleIdsByUserId(restricted.getId())).containsExactly(inactiveId);
        assertThat(rolePermissions.findByRoleId(defaultId)).extracting(RolePermission::getPermissionCode)
                .containsExactlyInAnyOrder("rag.chat.use", "rag.knowledge-base.view", "rag.knowledge-base.upload");
    }

    @Test
    void alreadyAssignedUsersDoNotIncreaseStartupQueriesOrLoadUserEntities() {
        initializer.run();
        Statistics stats = entityManager.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        long empty = countInitializationStatements(stats);
        Long roleId = createRole();
        for (int i = 0; i < 32; i++) {
            assign(createUser("assigned-" + i, User.Role.USER), roleId);
        }

        assertThat(countInitializationStatements(stats)).isEqualTo(empty);
        assertThat(stats.getEntityStatistics(User.class.getName()).getLoadCount()).isZero();
    }

    @Test
    void backfillUsesBatchesAndPreservesExistingRoleSettings() {
        initializer.run();
        Statistics stats = entityManager.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        long empty = countInitializationStatements(stats);
        BusinessRole existing = roles.findByCode(PermissionCatalogInitializer.DEFAULT_RAG_ROLE).orElseThrow();
        existing.setName("保留名称");
        existing.setActive(false);
        existing.setSystemRole(false);
        for (int i = 0; i < 257; i++) {
            createUser("unassigned-" + i, User.Role.USER);
        }

        assertThat(countInitializationStatements(stats)).isLessThanOrEqualTo(empty + 3);
        assertThat(stats.getEntityStatistics(User.class.getName()).getLoadCount()).isZero();
        assertThat(assignments.count()).isEqualTo(257);
        BusinessRole role = roles.findByCode(PermissionCatalogInitializer.DEFAULT_RAG_ROLE).orElseThrow();
        assertThat(role.getId()).isEqualTo(existing.getId());
        assertThat(role.getName()).isEqualTo("保留名称");
        assertThat(role.isActive()).isFalse();
        assertThat(role.isSystemRole()).isFalse();
    }

    @Test
    void backfillRechecksAssignmentsAndAccountTypeWhenWritingStaleCandidates() {
        initializer.run();
        Long defaultId = roles.findByCode(PermissionCatalogInitializer.DEFAULT_RAG_ROLE).orElseThrow().getId();
        User member = createUser("member", User.Role.USER);
        User promoted = createUser("promoted", User.Role.USER);
        List<Long> candidates = users.findIdsWithoutBusinessRole(User.Role.USER);
        assertThat(candidates).containsExactlyInAnyOrder(member.getId(), promoted.getId());

        Long roleId = createRole();
        assign(member, roleId);
        promoted.setRole(User.Role.ADMIN);
        assignments.assignIfUnassigned(candidates, User.Role.USER, defaultId);

        assertThat(assignments.findRoleIdsByUserId(member.getId())).containsExactly(roleId);
        assertThat(assignments.findRoleIdsByUserId(promoted.getId())).isEmpty();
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

    private long countInitializationStatements(Statistics stats) {
        entityManager.flush();
        entityManager.clear();
        stats.clear();
        initializer.run();
        entityManager.flush();
        return stats.getPrepareStatementCount();
    }

    private void assign(User member, Long roleId) {
        UserBusinessRole assignment = new UserBusinessRole();
        assignment.setUserId(member.getId());
        assignment.setRoleId(roleId);
        assignments.saveAndFlush(assignment);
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
