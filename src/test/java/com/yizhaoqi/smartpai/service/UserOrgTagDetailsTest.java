package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository.TagDetails;
import com.yizhaoqi.smartpai.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
class UserOrgTagDetailsTest {
    @Autowired private EntityManager em;
    @Autowired private UserRepository users;
    @Autowired private OrganizationTagRepository tags;
    private final UserService service = new UserService();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "userRepository", users);
        ReflectionTestUtils.setField(service, "organizationTagRepository", tags);
    }

    @Test
    void batchesOnlyDirectTagsInFirstOccurrenceOrderWithoutLoadingCreators() {
        user("member", " B , A, ,B ", "A");
        User creator = user("creator", null, null);
        tag(creator, "A", "说明", 2_097_153L);
        tag(creator, "B", "小文件", 512L);
        tag(creator, "PARENT", null, null);
        tag(creator, "DEFAULT", null, null);
        Statistics stats = startCounting();

        var result = service.getUserOrgTags("member");

        assertEquals(Map.of("orgTags", List.of("B", "A"), "primaryOrg", "A", "orgTagDetails", List.of(
                Map.of("tagId", "B", "name", "组织B", "description", "小文件",
                        "uploadMaxSizeBytes", 512L, "uploadMaxSizeMb", 0L),
                Map.of("tagId", "A", "name", "组织A", "description", "说明",
                        "uploadMaxSizeBytes", 2_097_153L, "uploadMaxSizeMb", 2L))), result);
        assertEquals(2, stats.getPrepareStatementCount());
        assertEquals(1, stats.getEntityLoadCount());
    }

    @Test
    void missingTagsRemainInMembershipButHaveNoDetails() {
        user("member", "TEAM,team,missing,TEAM", "missing");
        tag(user("creator", null, null), "TEAM", null, null);
        Statistics stats = startCounting();

        var result = service.getUserOrgTags("member");

        assertEquals(List.of("TEAM", "team", "missing"), result.get("orgTags"));
        assertEquals("missing", result.get("primaryOrg"));
        var details = (List<?>) result.get("orgTagDetails");
        assertEquals(1, details.size());
        var team = (Map<?, ?>) details.get(0);
        assertEquals("TEAM", team.get("tagId"));
        assertNull(team.get("description"));
        assertNull(team.get("uploadMaxSizeBytes"));
        assertNull(team.get("uploadMaxSizeMb"));
        assertEquals(5, team.size());
        assertEquals(1, stats.getEntityLoadCount());
    }

    @Test
    void preservesEachBindingWhenDatabaseIgnoresCaseAndAccents() {
        user("member", "TEAM, cafe, team, Café", "team");
        var ids = List.of("TEAM", "cafe", "team", "Café");
        var team = new TagDetails("TEAM", "门店", null, null);
        var cafe = new TagDetails("Café", "总部", null, null);
        // H2 默认区分大小写。模拟 MySQL 的 IN 合并等值行，单查按原始输入仍能命中。
        var collatedTags = mock(OrganizationTagRepository.class);
        when(collatedTags.findDetailsByTagIdIn(ids)).thenReturn(List.of(cafe, team));
        when(collatedTags.findDetailsByTagId("team")).thenReturn(Optional.of(team));
        when(collatedTags.findDetailsByTagId("cafe")).thenReturn(Optional.of(cafe));
        ReflectionTestUtils.setField(service, "organizationTagRepository", collatedTags);

        var result = service.getUserOrgTags("member");

        assertEquals(ids, result.get("orgTags"));
        assertEquals("team", result.get("primaryOrg"));
        var details = (List<?>) result.get("orgTagDetails");
        assertEquals(List.of("TEAM", "Café", "TEAM", "Café"),
                details.stream().map(detail -> ((Map<?, ?>) detail).get("tagId")).toList());
    }

    @Test
    void singleTagSkipsCreatorAndKeepsNonPositiveLimit() {
        user("member", "TEAM", null);
        tag(user("creator", null, null), "TEAM", null, 0L);
        Statistics stats = startCounting();

        var result = service.getUserOrgTags("member");

        var team = (Map<?, ?>) ((List<?>) result.get("orgTagDetails")).get(0);
        assertEquals(0L, team.get("uploadMaxSizeBytes"));
        assertNull(team.get("uploadMaxSizeMb"));
        assertEquals(2, stats.getPrepareStatementCount());
        assertEquals(1, stats.getEntityLoadCount());
    }

    @Test
    void noMatchingTagsNeedOnlyOneDetailQuery() {
        user("member", "missing,absent", null);
        Statistics stats = startCounting();

        var result = service.getUserOrgTags("member");

        assertEquals(List.of("missing", "absent"), result.get("orgTags"));
        assertEquals(List.of(), result.get("orgTagDetails"));
        assertNull(result.get("primaryOrg"));
        assertEquals(2, stats.getPrepareStatementCount());
    }

    @Test
    void emptyMembershipSkipsDetailLookup() {
        user("member", " , , ", null);
        Statistics stats = startCounting();

        var result = service.getUserOrgTags("member");

        assertEquals(List.of(), result.get("orgTags"));
        assertEquals(List.of(), result.get("orgTagDetails"));
        assertEquals(1, stats.getPrepareStatementCount());
    }

    @Test
    void unknownUserStillReturnsNotFound() {
        CustomException error = assertThrows(CustomException.class, () -> service.getUserOrgTags("absent"));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
    }

    private User user(String username, String orgTags, String primaryOrg) {
        User user = new User();
        user.setUsername(username);
        user.setPassword("unused");
        user.setRole(User.Role.USER);
        user.setOrgTags(orgTags);
        user.setPrimaryOrg(primaryOrg);
        em.persist(user);
        return user;
    }

    private void tag(User creator, String id, String description, Long limit) {
        OrganizationTag tag = new OrganizationTag();
        tag.setTagId(id);
        tag.setName("组织" + id);
        tag.setDescription(description);
        tag.setUploadMaxSizeBytes(limit);
        tag.setParentTag("PARENT");
        tag.setCreatedBy(creator);
        em.persist(tag);
    }

    private Statistics startCounting() {
        em.flush();
        em.clear();
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }
}
