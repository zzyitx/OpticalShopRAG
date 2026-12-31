package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DataJpaTest(showSql = false)
@ActiveProfiles("test")
class OrgTagCacheServiceTest {

    @Autowired EntityManager em;
    @Autowired OrganizationTagRepository organizations;

    @Test
    void walksEachParentChainInOrderWithoutLoadingOrganizationsOrCreators() {
        User member = new User();
        member.setUsername("member");
        member.setPassword("unused");
        member.setRole(User.Role.USER);
        member.setOrgTags(" TEAM ,PRIVATE_member,TEAM,OTHER,MISSING,BLANK,PERSONAL");
        em.persist(member);
        tag("TEAM", "PARENT", member);
        tag("PARENT", "TEAM", member);
        tag("OTHER", "PARENT", member);
        tag("BLANK", " ", member);
        tag("PERSONAL", "PRIVATE_member", member);
        em.flush();
        em.clear();

        OrgTagCacheService service = new OrgTagCacheService();
        ReflectionTestUtils.setField(service, "organizationTagRepository", organizations);
        var result = service.getUserEffectiveOrgTags(member);

        assertThat(result).containsExactly("TEAM", "PARENT", "OTHER", "MISSING", "BLANK", "PERSONAL", "DEFAULT");
        assertThrows(UnsupportedOperationException.class, () -> result.add("EXTRA"));
        assertThat(em.unwrap(Session.class).getStatistics().getEntityCount()).isZero();
    }

    private void tag(String id, String parent, User creator) {
        OrganizationTag tag = new OrganizationTag();
        tag.setTagId(id);
        tag.setName(id);
        tag.setParentTag(parent);
        tag.setCreatedBy(creator);
        em.persist(tag);
    }
}
