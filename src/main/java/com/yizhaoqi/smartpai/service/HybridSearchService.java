package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.KnnQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.MatchQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TermQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.TermsQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.TermsQueryField;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.Rescore;
import co.elastic.clients.elasticsearch.core.search.RescoreQuery;
import co.elastic.clients.elasticsearch.core.search.SourceConfig;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;

/**
 * 混合搜索服务：结合全文匹配与向量检索，并在每个召回分支中严格执行文档可见性过滤。
 */
@Service
public class HybridSearchService {

    private static final Logger logger = LoggerFactory.getLogger(HybridSearchService.class);
    private static final String KNOWLEDGE_INDEX = "knowledge_base";
    private static final int KNN_RECALL_MULTIPLIER = 30;
    private static final double RESCORE_QUERY_WEIGHT = 0.2d;
    private static final double RESCORE_BM25_WEIGHT = 1.0d;
    private static final double TEXT_ONLY_MIN_SCORE = 0.3d;
    // 检索结果只需分块标识、正文和引用位置。可见性由查询和 MySQL 复核，文档向量无需回传。
    private static final SourceConfig SEARCH_RESULT_SOURCE = SourceConfig.of(source -> source.filter(filter ->
            filter.includes("fileMd5", "chunkId", "textContent", "pageNumber", "anchorText")));

    @Autowired
    private ElasticsearchClient esClient;

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OrgTagCacheService orgTagCacheService;

    @Autowired
    private FileUploadRepository fileUploadRepository;

    /**
     * 按当前用户权限执行混合搜索，仅返回本人文档、公开文档及所属组织文档。
     */
    public List<SearchResult> searchWithPermission(String query, String userId, int topK) {
        try {
            User user = resolveUser(userId);
            List<String> effectiveOrgTags = orgTagCacheService.getUserEffectiveOrgTags(user);
            String ownerUserId = user.getId().toString();
            return searchVisible(query, topK, userId, ownerUserId, effectiveOrgTags);
        } catch (Exception e) {
            logger.error("带权限的搜索失败", e);
            return Collections.emptyList();
        }
    }

    /**
     * 无用户身份的旧入口，仅检索公开文档。
     */
    public List<SearchResult> search(String query, int topK) {
        return searchVisible(query, topK, "system", null, Collections.emptyList());
    }

    private User resolveUser(String identifier) {
        Optional<User> userOptional;
        try {
            Long numericId = Long.parseLong(identifier);
            userOptional = userRepository.findById(numericId);
        } catch (NumberFormatException ignored) {
            userOptional = userRepository.findByUsername(identifier);
        }

        if (userOptional.isEmpty()) {
            throw new NoSuchElementException("用户不存在: " + identifier);
        }
        return userOptional.get();
    }

    /**
     * 构建公开文档过滤条件：兼容历史索引字段 isPublic 与当前字段 public。
     * 至少一个字段显式为 true，且两个字段都不能显式为 false，才视为公开文档。
     */
    private Query buildPublicVisibilityQuery() {
        BoolQuery.Builder publicBool = new BoolQuery.Builder();
        publicBool.should(buildBooleanTermQuery("public", true));
        publicBool.should(buildBooleanTermQuery("isPublic", true));
        publicBool.minimumShouldMatch("1");
        publicBool.mustNot(buildBooleanTermQuery("public", false));
        publicBool.mustNot(buildBooleanTermQuery("isPublic", false));
        return new Query.Builder().bool(publicBool.build()).build();
    }

    /**
     * 构建文档可见性过滤条件：无用户身份时仅允许公开文档；有用户身份时允许公开、本人及所属组织文档。
     */
    private Query buildVisibilityFilter(String ownerUserId, List<String> orgTags) {
        Query publicQuery = buildPublicVisibilityQuery();
        if (ownerUserId == null) {
            return publicQuery;
        }

        BoolQuery.Builder visibilityBool = new BoolQuery.Builder();
        visibilityBool.should(publicQuery);
        visibilityBool.should(buildStringTermQuery("userId", ownerUserId));
        if (orgTags != null && !orgTags.isEmpty()) {
            visibilityBool.should(buildOrgTagsTermsQuery(orgTags));
        }
        visibilityBool.minimumShouldMatch("1");
        return new Query.Builder().bool(visibilityBool.build()).build();
    }

    private Query buildBooleanTermQuery(String field, boolean value) {
        TermQuery termQuery = new TermQuery.Builder()
                .field(field)
                .value(value)
                .build();
        return new Query.Builder().term(termQuery).build();
    }

    private Query buildStringTermQuery(String field, String value) {
        TermQuery termQuery = new TermQuery.Builder()
                .field(field)
                .value(value)
                .build();
        return new Query.Builder().term(termQuery).build();
    }

    private Query buildOrgTagsTermsQuery(List<String> orgTags) {
        List<FieldValue> tagFieldValues = new ArrayList<>(orgTags.size());
        for (String tag : orgTags) {
            tagFieldValues.add(FieldValue.of(tag));
        }
        TermsQueryField termsField = new TermsQueryField.Builder()
                .value(tagFieldValues)
                .build();
        TermsQuery termsQuery = new TermsQuery.Builder()
                .field("orgTag")
                .terms(termsField)
                .build();
        return new Query.Builder().terms(termsQuery).build();
    }

    private Query buildTextMatchQuery(String queryText, Query visibilityFilter) {
        MatchQuery matchQuery = new MatchQuery.Builder()
                .field("textContent")
                .query(queryText)
                .build();
        Query contentQuery = new Query.Builder().match(matchQuery).build();

        BoolQuery boolQuery = new BoolQuery.Builder()
                .must(contentQuery)
                .filter(visibilityFilter)
                .build();
        return new Query.Builder().bool(boolQuery).build();
    }

    /**
     * 构建混合检索请求：ES 会将顶层 query 与 kNN 命中取并集，因此两个召回分支都必须附加同一可见性过滤器。
     */
    private SearchRequest buildHybridSearchRequest(String queryText,
                                                   int topK,
                                                   List<Float> queryVector,
                                                   Query textQuery,
                                                   Query visibilityFilter) {
        int recallK = topK * KNN_RECALL_MULTIPLIER;

        KnnQuery knnQuery = new KnnQuery.Builder()
                .field("vector")
                .queryVector(queryVector)
                .k(recallK)
                .numCandidates(recallK)
                .filter(visibilityFilter)
                .build();

        MatchQuery rescoreMatch = new MatchQuery.Builder()
                .field("textContent")
                .query(queryText)
                .operator(Operator.And)
                .build();
        RescoreQuery rescoreQuery = new RescoreQuery.Builder()
                .queryWeight(RESCORE_QUERY_WEIGHT)
                .rescoreQueryWeight(RESCORE_BM25_WEIGHT)
                .query(new Query.Builder().match(rescoreMatch).build())
                .build();
        Rescore rescore = new Rescore.Builder()
                .windowSize(recallK)
                .query(rescoreQuery)
                .build();

        return new SearchRequest.Builder()
                .index(KNOWLEDGE_INDEX)
                .source(SEARCH_RESULT_SOURCE)
                .size(topK)
                .query(textQuery)
                .knn(knnQuery)
                .rescore(rescore)
                .build();
    }

    private SearchRequest buildFallbackTextSearchRequest(int topK, Query textQuery, boolean hasOwner) {
        SearchRequest.Builder builder = new SearchRequest.Builder()
                .index(KNOWLEDGE_INDEX)
                .source(SEARCH_RESULT_SOURCE)
                .size(topK)
                .query(textQuery);
        if (hasOwner) {
            builder.minScore(TEXT_ONLY_MIN_SCORE);
        }
        return builder.build();
    }

    private List<SearchResult> searchVisible(String query,
                                             int topK,
                                             String requester,
                                             String ownerUserId,
                                             List<String> orgTags) {
        Query visibilityFilter = buildVisibilityFilter(ownerUserId, orgTags);
        Query textQuery = buildTextMatchQuery(query, visibilityFilter);
        List<Float> queryVector = embedToVectorList(query, requester);

        if (queryVector != null) {
            SearchRequest hybridRequest = buildHybridSearchRequest(
                    query, topK, queryVector, textQuery, visibilityFilter
            );
            try {
                return executeSearchAndFilterVisibleFiles(hybridRequest, "HYBRID", ownerUserId, orgTags);
            } catch (Exception e) {
                logger.warn("混合检索失败，使用同一可见性条件执行文本检索", e);
            }
        }

        SearchRequest fallbackRequest = buildFallbackTextSearchRequest(topK, textQuery, ownerUserId != null);
        try {
            return executeSearchAndFilterVisibleFiles(fallbackRequest, "TEXT_ONLY", ownerUserId, orgTags);
        } catch (IOException e) {
            throw new IllegalStateException("文本检索失败", e);
        }
    }

    private List<SearchResult> executeSearchAndFilterVisibleFiles(SearchRequest request,
                                                                  String mode,
                                                                  String ownerUserId,
                                                                  List<String> orgTags) throws IOException {
        SearchResponse<EsDocument> response = esClient.search(request, EsDocument.class);
        List<Hit<EsDocument>> hits = response.hits().hits();
        if (hits.isEmpty()) {
            return Collections.emptyList();
        }

        // 文件状态变更或索引滞后时，以 MySQL 中当前可见的上传记录为准，避免暴露同 MD5 的其他组织文件名。
        List<String> fileMd5List = collectDistinctFileMd5s(hits);
        Map<String, FileUpload> visibleFileMap = loadVisibleFileMap(fileMd5List, ownerUserId, orgTags);

        List<SearchResult> results = new ArrayList<>();
        for (Hit<EsDocument> hit : hits) {
            EsDocument document = hit.source();
            if (document == null) {
                continue;
            }
            FileUpload visibleFile = visibleFileMap.get(document.getFileMd5());
            if (visibleFile == null) {
                continue;
            }
            results.add(buildSearchResult(document, visibleFile, hit.score(), mode, ownerUserId));
        }
        return results;
    }

    private List<String> collectDistinctFileMd5s(List<Hit<EsDocument>> hits) {
        Set<String> md5Set = new LinkedHashSet<>();
        for (Hit<EsDocument> hit : hits) {
            EsDocument document = hit.source();
            if (document != null) {
                md5Set.add(document.getFileMd5());
            }
        }
        return new ArrayList<>(md5Set);
    }

    private Map<String, FileUpload> loadVisibleFileMap(List<String> fileMd5List,
                                                       String ownerUserId,
                                                       List<String> orgTags) {
        List<FileUpload> uploadedFiles = fileUploadRepository.findByFileMd5In(fileMd5List);
        Map<String, FileUpload> visibleFileMap = new HashMap<>();
        for (FileUpload file : uploadedFiles) {
            if (!isFileVisibleToUser(file, ownerUserId, orgTags)) {
                continue;
            }
            // 同一个 MD5 若存在多条可见记录，保留第一条命中记录
            visibleFileMap.putIfAbsent(file.getFileMd5(), file);
        }
        return visibleFileMap;
    }

    private boolean isFileVisibleToUser(FileUpload file, String ownerUserId, List<String> orgTags) {
        if (file.isPublic()) {
            return true;
        }
        if (ownerUserId == null) {
            return false;
        }
        if (ownerUserId.equals(file.getUserId())) {
            return true;
        }
        return file.getOrgTag() != null && orgTags != null && orgTags.contains(file.getOrgTag());
    }

    private SearchResult buildSearchResult(EsDocument document,
                                           FileUpload visibleFile,
                                           Double score,
                                           String mode,
                                           String ownerUserId) {
        String resultUserId = ownerUserId == null ? null : visibleFile.getUserId();
        String resultOrgTag = ownerUserId == null ? null : visibleFile.getOrgTag();
        return new SearchResult(
                document.getFileMd5(),
                document.getChunkId(),
                document.getTextContent(),
                score,
                resultUserId,
                resultOrgTag,
                visibleFile.isPublic(),
                visibleFile.getFileName(),
                document.getPageNumber(),
                document.getAnchorText(),
                mode,
                document.getTextContent()
        );
    }

    /**
     * 生成查询向量，返回 List<Float>，失败时返回 null
     */
    private List<Float> embedToVectorList(String text, String requesterId) {
        try {
            List<float[]> vecs = embeddingClient.embed(List.of(text), requesterId, EmbeddingClient.UsageType.QUERY);
            if (vecs == null || vecs.isEmpty()) {
                logger.warn("生成的向量为空");
                return null;
            }
            float[] raw = vecs.get(0);
            List<Float> list = new ArrayList<>(raw.length);
            for (float v : raw) {
                list.add(v);
            }
            return list;
        } catch (Exception e) {
            logger.error("生成向量失败", e);
            return null;
        }
    }
}
