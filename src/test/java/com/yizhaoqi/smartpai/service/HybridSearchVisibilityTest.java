package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HybridSearchVisibilityTest {

    @ParameterizedTest
    @CsvSource({"true,true,false", "true,false,false", "false,true,false", "false,false,false",
            "true,true,true", "false,true,true"})
    void allRecallBranchesRequireTheSameVisibility(boolean member, boolean vector, boolean failHybrid) throws Exception {
        HybridSearchService search = new HybridSearchService();
        UserRepository users = mock(UserRepository.class);
        User user = new User();
        user.setId(42L);
        user.setUsername("member");
        user.setOrgTags("TEAM");
        when(users.findById(42L)).thenReturn(Optional.of(user));
        ReflectionTestUtils.setField(search, "userRepository", users);
        OrgTagCacheService tags = new OrgTagCacheService();
        ReflectionTestUtils.setField(tags, "organizationTagRepository", mock(OrganizationTagRepository.class));
        ReflectionTestUtils.setField(search, "orgTagCacheService", tags);
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        when(embedding.embed(anyList(), anyString(), eq(EmbeddingClient.UsageType.QUERY)))
                .thenReturn(vector ? List.of(new float[]{1f}) : List.of());
        ReflectionTestUtils.setField(search, "embeddingClient", embedding);

        ElasticsearchTransport transport = mock(ElasticsearchTransport.class);
        when(transport.jsonpMapper()).thenReturn(new JacksonJsonpMapper());
        List<SearchRequest> requests = new ArrayList<>();
        // 一个 ES 命中在 MySQL 中已转为其他组织私有，另一个 MD5 同时有公开与私有上传记录。
        EsDocument staleHit = new EsDocument();
        staleHit.setFileMd5("stale");
        EsDocument sharedHit = new EsDocument();
        sharedHit.setFileMd5("shared");
        FileUploadRepository uploads = mock(FileUploadRepository.class);
        when(uploads.findByFileMd5In(List.of("stale", "shared"))).thenReturn(List.of(
                upload("stale", "hidden.pdf", false),
                upload("shared", "private-alias.pdf", false),
                upload("shared", "visible.pdf", true)));
        ReflectionTestUtils.setField(search, "fileUploadRepository", uploads);
        SearchResponse<EsDocument> response = SearchResponse.of(r -> r.took(1).timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(2).relation(TotalHitsRelation.Eq))
                        .hits(hit -> hit.index("knowledge_base").id("1").score(1d).source(staleHit))
                        .hits(hit -> hit.index("knowledge_base").id("2").score(1d).source(sharedHit))));
        when(transport.performRequest(any(SearchRequest.class), any(), any())).thenAnswer(invocation -> {
            requests.add(invocation.getArgument(0));
            if (failHybrid && requests.size() == 1) {
                throw new IOException("synthetic transport failure");
            }
            return response;
        });
        ReflectionTestUtils.setField(search, "esClient", new ElasticsearchClient(transport));

        List<SearchResult> results = member ? search.searchWithPermission("sample", "42", 3) : search.search("sample", 3);
        assertThat(results).extracting(SearchResult::getFileName).containsExactly("visible.pdf");

        assertThat(requests).hasSize(failHybrid ? 2 : 1);
        JsonNode body = new ObjectMapper().readTree(JsonpUtils.toJsonString(requests.get(0), new JacksonJsonpMapper()));
        JsonNode filter = body.at("/query/bool/filter/0");
        assertThat(filter.isMissingNode()).isFalse();
        JsonNode published = member ? filter.at("/bool/should/0") : filter;
        assertThat(published.at("/bool/should/0/term/public/value").asBoolean()).isTrue();
        assertThat(published.at("/bool/should/1/term/isPublic/value").asBoolean()).isTrue();
        assertThat(published.at("/bool/minimum_should_match").asText()).isEqualTo("1");
        assertThat(published.at("/bool/must_not/0/term/public/value").isBoolean()).isTrue();
        assertThat(published.at("/bool/must_not/0/term/public/value").booleanValue()).isFalse();
        assertThat(published.at("/bool/must_not/1/term/isPublic/value").isBoolean()).isTrue();
        assertThat(published.at("/bool/must_not/1/term/isPublic/value").booleanValue()).isFalse();
        if (member) {
            assertThat(filter.at("/bool/minimum_should_match").asText()).isEqualTo("1");
            assertThat(filter.toString()).contains("\"public\"", "\"userId\"", "\"42\"", "\"orgTag\"", "\"TEAM\"");
        } else {
            assertThat(filter.toString()).doesNotContain("userId", "orgTag");
        }
        if (vector) {
            assertThat(body.at("/knn/0/filter/0")).isEqualTo(filter);
        } else {
            assertThat(body.has("knn")).isFalse();
        }
        if (failHybrid) {
            JsonNode fallback = new ObjectMapper().readTree(JsonpUtils.toJsonString(requests.get(1), new JacksonJsonpMapper()));
            assertThat(fallback.at("/query/bool/filter/0")).isEqualTo(filter);
            assertThat(fallback.has("knn")).isFalse();
        }
    }

    private FileUpload upload(String md5, String name, boolean published) {
        FileUpload upload = new FileUpload();
        upload.setFileMd5(md5);
        upload.setUserId("other");
        upload.setOrgTag("OTHER");
        upload.setPublic(published);
        upload.setFileName(name);
        return upload;
    }

    @Test
    void historicalPublicFieldDeserializesAndNewDocumentsUseTheCanonicalField() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        EsDocument historical = mapper.readValue("{\"isPublic\":true}", EsDocument.class);
        assertThat(historical.isPublic()).isTrue();
        JsonNode serialized = mapper.valueToTree(historical);
        assertThat(serialized.path("public").asBoolean()).isTrue();
        assertThat(serialized.has("isPublic")).isFalse();
    }
}
