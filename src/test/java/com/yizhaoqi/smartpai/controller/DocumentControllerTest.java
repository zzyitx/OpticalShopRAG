package com.yizhaoqi.smartpai.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.service.DocumentService;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
class DocumentControllerTest {
    @Autowired EntityManager em;
    @Autowired OrganizationTagRepository tags;
    private final DocumentService documents = mock(DocumentService.class);
    private final DocumentController controller = new DocumentController();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "documentService", documents);
        ReflectionTestUtils.setField(controller, "organizationTagRepository", tags);
    }

    @Test
    void pageKeepsOwnerOrderAndLoadsOnlyDisplayNamesInOneQuery() throws Exception {
        persistTags(List.of("north", "south"));
        // 模拟服务层已完成权限过滤和去重的列表。页外标签不存在，若参与查名会多出回退查询。
        var files = IntStream.rangeClosed(1, 12)
                .mapToObj(i -> file(i, switch (i) {
                    case 4, 5 -> "north";
                    case 6 -> "south";
                    default -> "other";
                })).toList();
        when(documents.getAccessibleFiles("1", "north,south")).thenReturn(files);
        var stats = startCounting();

        var response = MockMvcBuilders.standaloneSetup(controller).build()
                .perform(get("/api/v1/documents/accessible").requestAttr("userId", "1")
                        .requestAttr("orgTags", "north,south").param("page", "2").param("size", "3"))
                .andExpect(status().isOk()).andReturn().getResponse();

        JsonNode page = json.readTree(response.getContentAsByteArray()).get("data");
        assertThat(page.get("totalElements").asInt()).isEqualTo(12);
        assertThat(page.get("number").asInt()).isEqualTo(2);
        assertThat(page.get("size").asInt()).isEqualTo(3);
        assertThat(page.get("data")).isEqualTo(page.get("content"));
        JsonNode rows = page.get("data");
        assertThat(rows.findValuesAsText("userId")).containsExactly("4", "5", "6");
        assertThat(rows.findValuesAsText("orgTag")).containsExactly("north", "north", "south");
        assertThat(rows.findValuesAsText("orgTagName"))
                .containsExactly("team-north", "team-north", "team-south");
        assertThat(rows.findValuesAsText("public")).containsExactly("true", "false", "true");
        assertThat(rows.findValues("isPublic")).isEqualTo(rows.findValues("public"));
        assertThat(stats.getPrepareStatementCount()).isOne();
        assertThat(stats.getEntityLoadCount()).isZero();
    }

    @Test
    void unpagedListSplitsLargeNameQueriesAndKeepsTheLastRow() {
        var ids = IntStream.rangeClosed(1, 501).mapToObj(i -> "org-" + i).toList();
        persistTags(ids);
        when(documents.getAccessibleFiles("1", null)).thenReturn(
                IntStream.rangeClosed(1, 501).mapToObj(i -> file(i, "org-" + i)).toList());
        var stats = startCounting();
        JsonNode rows = accessible(null, null);
        assertThat(rows.isArray()).isTrue();
        assertThat(rows.size()).isEqualTo(501);
        assertThat(rows.get(500).get("orgTagName").asText()).isEqualTo("team-org-501");
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
        assertThat(stats.getEntityLoadCount()).isZero();
    }

    @Test
    void unpagedAndUploadedListsPreserveUnknownAndEmptyTagsAndResolveEachIdOncePerRequest() {
        var repository = mock(OrganizationTagRepository.class);
        ReflectionTestUtils.setField(controller, "organizationTagRepository", repository);
        OrganizationTag tag = new OrganizationTag();
        tag.setTagId("Café");
        tag.setName("team");
        // 第一次模拟 MySQL 忽略重音和大小写的匹配，第二次模拟整批查询不可用。
        var match = mock(OrganizationTagRepository.TagName.class);
        when(match.getTagId()).thenReturn(tag.getTagId());
        when(match.getName()).thenReturn(tag.getName());
        when(repository.findNamesByTagIdIn(List.of("cafe", "missing", "failed")))
                .thenReturn(List.of(match))
                .thenThrow(new IllegalStateException("batch unavailable"));
        when(repository.findByTagId("cafe")).thenReturn(Optional.of(tag));
        when(repository.findByTagId("failed")).thenThrow(new IllegalStateException("unavailable"));
        var files = List.of(file(1, "cafe"), file(2, "cafe"), file(3, "missing"),
                file(4, "failed"), file(5, null), file(6, ""));
        when(documents.getAccessibleFiles("1", null)).thenReturn(files);
        when(documents.getUserUploadedFiles("1")).thenReturn(files);
        JsonNode rows = accessible(null, null);
        assertThat(rows.isArray()).isTrue();
        assertThat(rows.findValues("orgTagName")).extracting(JsonNode::textValue)
                .containsExactly("team", "team", "missing", "failed", null, null);
        var uploads = controller.getUserUploadedFiles("1");
        assertThat(json.valueToTree(uploads.getBody()).get("data")).isEqualTo(rows);
        verify(repository, times(2)).findNamesByTagIdIn(List.of("cafe", "missing", "failed"));
        verify(repository, times(2)).findByTagId("cafe");
    }

    @Test
    void pageBeyondEndSkipsLookupsEvenWhenOffsetExceedsIntegerRange() {
        when(documents.getAccessibleFiles("1", null)).thenReturn(List.of(file(1, "outside")));
        var stats = startCounting();
        JsonNode page = accessible(Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertThat(page.get("totalElements").asInt()).isOne();
        assertThat(page.get("data").size()).isZero();
        assertThat(page.get("content")).isEqualTo(page.get("data"));
        assertThat(stats.getPrepareStatementCount()).isZero();
    }

    @Test
    void eitherParameterEnablesPagingWithDefaultPageOneAndSizeTen() {
        when(documents.getAccessibleFiles("1", null)).thenReturn(
                IntStream.rangeClosed(1, 11).mapToObj(i -> file(i, null)).toList());
        var stats = startCounting();
        assertThat(accessible(2, null).get("data").findValuesAsText("userId")).containsExactly("11");
        assertThat(accessible(null, 2).get("data").findValuesAsText("userId")).containsExactly("1", "2");
        JsonNode page = accessible(-1, 0);
        assertThat(page.get("number").asInt()).isOne();
        assertThat(page.get("size").asInt()).isEqualTo(10);
        assertThat(page.get("data").size()).isEqualTo(10);
        assertThat(stats.getPrepareStatementCount()).isZero();
    }

    private JsonNode accessible(Integer page, Integer size) {
        var response = controller.getAccessibleFiles("1", null, page, size);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return json.valueToTree(response.getBody()).get("data");
    }

    private Statistics startCounting() {
        em.flush();
        em.clear();
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }

    private void persistTags(List<String> ids) {
        User creator = new User();
        creator.setUsername("creator");
        creator.setPassword("unused");
        creator.setRole(User.Role.USER);
        em.persist(creator);
        for (String id : ids) {
            OrganizationTag tag = new OrganizationTag();
            tag.setTagId(id);
            tag.setName("team-" + id);
            tag.setCreatedBy(creator);
            em.persist(tag);
        }
    }

    private FileUpload file(int owner, String tag) {
        FileUpload file = new FileUpload();
        file.setUserId(String.valueOf(owner));
        file.setFileMd5("a".repeat(32));
        file.setOrgTag(tag);
        file.setPublic(owner % 2 == 0);
        return file;
    }
}
