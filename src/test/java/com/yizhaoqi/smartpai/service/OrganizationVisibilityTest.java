package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.controller.PermissionAdminController;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OrganizationVisibilityTest {
    @Mock UserRepository users;
    @Mock OrganizationTagRepository organizations;
    @Mock RedisTemplate<String, Object> redis;
    @Mock ListOperations<String, Object> lists;
    @Mock FileUploadRepository files;
    @Mock UserBusinessRoleRepository roles;
    @Mock UserPermissionOverrideRepository overrides;
    @Mock PermissionService permissions;
    @InjectMocks OrgTagCacheService tags;
    @InjectMocks UserService userService;
    @InjectMocks DocumentService documents;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        ReflectionTestUtils.setField(documents, "orgTagCacheService", tags);
        User member = new User();
        member.setUsername("member");
        member.setId(42L);
        member.setRole(User.Role.USER);
        member.setOrgTags("TEAM");
        when(users.findById(42L)).thenReturn(Optional.of(member));
        when(organizations.findParentTagByTagId("TEAM")).thenReturn(Optional.of("PARENT"));
        when(redis.opsForList()).thenReturn(lists);
        when(lists.range("user:effective_org_tags:member", 0, -1)).thenReturn(List.of("OLD"));
    }

    @Test
    void previewUsesCurrentMembershipAndParentsDespiteAnOldEffectiveCacheAndToken() {
        documents.getAccessibleFiles("42", "OLD");
        verify(files).findAccessibleFilesWithTags(eq("42"), argThat(actual ->
                Set.copyOf(actual).equals(Set.of("DEFAULT", "TEAM", "PARENT"))));
    }

    @Test
    void readsParentsAgainAfterRevocationAndOnlyInheritsFromExplicitDefault() {
        User member = users.findById(42L).orElseThrow();
        when(organizations.findParentTagByTagId("DEFAULT")).thenReturn(Optional.of("ROOT"));
        assertThat(tags.getUserEffectiveOrgTags(member)).containsExactly("TEAM", "PARENT", "DEFAULT");

        when(organizations.findParentTagByTagId("TEAM")).thenReturn(Optional.empty());
        assertThat(tags.getUserEffectiveOrgTags(member)).containsExactly("TEAM", "DEFAULT");

        member.setOrgTags("DEFAULT,TEAM");
        assertThat(tags.getUserEffectiveOrgTags(member)).containsExactly("DEFAULT", "ROOT", "TEAM");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void authorizationClearsAllThreeLegacyKeysOnlyAfterCommit(boolean commit) {
        when(organizations.existsByTagId("TEAM")).thenReturn(true);
        PermissionAdminController controller = new PermissionAdminController(mock(PermissionRepository.class),
                mock(BusinessRoleRepository.class), mock(RolePermissionRepository.class), roles, overrides, users, permissions, tags, userService);
        TransactionSynchronizationManager.initSynchronization();
        try {
            controller.updateUserAuthorization(42L, new PermissionAdminController.UserAuthorizationRequest(
                    List.of(), Set.of(), Set.of(), List.of("TEAM"), "TEAM"));
            verifyNoInteractions(redis);
            List<TransactionSynchronization> callbacks = TransactionSynchronizationManager.getSynchronizations();
            assertThat(callbacks).hasSize(1);
            if (commit) {
                callbacks.forEach(TransactionSynchronization::afterCommit);
                verify(redis).delete(List.of("user:org_tags:member", "user:primary_org:member", "user:effective_org_tags:member"));
            } else {
                callbacks.forEach(callback -> callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
                verifyNoInteractions(redis);
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void organizationAssignmentRemovesTheRevokedPrimaryAndKeepsThePersonalSpace() {
        ReflectionTestUtils.setField(userService, "orgTagCacheService", tags);
        User admin = new User();
        admin.setRole(User.Role.ADMIN);
        when(users.findByUsername("admin")).thenReturn(Optional.of(admin));
        User member = users.findById(42L).orElseThrow();
        member.setOrgTags("OLD,PRIVATE_member");
        member.setPrimaryOrg("OLD");
        when(organizations.existsByTagId("TEAM")).thenReturn(true);

        userService.assignOrgTagsToUser(42L, List.of("TEAM"), "admin");

        assertThat(OrgTagCacheService.directTags(member)).containsExactlyInAnyOrder("TEAM", "PRIVATE_member");
        assertThat(member.getPrimaryOrg()).isEqualTo("PRIVATE_member");
        verify(redis).delete(List.of("user:org_tags:member", "user:primary_org:member", "user:effective_org_tags:member"));
    }
}
