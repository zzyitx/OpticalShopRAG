package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import com.yizhaoqi.smartpai.entity.EsDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

// Elasticsearch操作封装服务
@Service
public class ElasticsearchService {

    private static final Logger logger = LoggerFactory.getLogger(ElasticsearchService.class);

    @Autowired
    private ElasticsearchClient esClient;

    /**
     * 批量索引文档到Elasticsearch中
     * 通过接收一个EsDocument对象列表，将这些文档批量索引到名为"knowledge_base"的索引中
     * 使用Elasticsearch的Bulk API来执行批量索引操作，以提高索引效率
     *
     * @param documents 文档列表，每个文档都将被索引到Elasticsearch中
     */
    public void bulkIndex(List<EsDocument> documents) {
        try {
            logger.info("开始批量索引文档到Elasticsearch，文档数量: {}", documents.size());
            
            List<BulkOperation> bulkOperations = documents.stream()
                    .map(doc -> BulkOperation.of(op -> op.index(idx -> idx
                            .index("knowledge_base") // 指定索引名称
                            .id(doc.getId()) // 使用文档的ID作为Elasticsearch中的文档ID
                            .document(doc) // 将文档对象作为数据源
                    )))
                    .toList();

            // 后续的按条件删除依赖搜索可见性，不能在新批次仍不可见时标记索引完成。
            BulkRequest request = BulkRequest.of(b -> b.operations(bulkOperations).refresh(Refresh.WaitFor));
            
            BulkResponse response = esClient.bulk(request);
            
            if (response.errors()) {
                logger.error("批量索引过程中发生错误:");
                for (BulkResponseItem item : response.items()) {
                    if (item.error() != null) {
                        logger.error("文档索引失败 - ID: {}, 错误: {}", item.id(), item.error().reason());
                    }
                }
                throw new RuntimeException("批量索引部分失败，请检查日志");
            } else {
                logger.info("批量索引成功完成，文档数量: {}", documents.size());
            }
        } catch (Exception e) {
            logger.error("批量索引失败，文档数量: {}", documents.size(), e);
            throw new RuntimeException("批量索引失败", e);
        }
    }

    // 仅在最后一个上传引用被删除时清理全部历史索引（包括缺少上传者的旧数据）。
    public void deleteByFileMd5(String fileMd5) {
        deleteMatching(Query.of(q -> q.term(t -> t.field("fileMd5").value(fileMd5))));
    }

    public void deleteByFileMd5AndUserId(String fileMd5, String userId) {
        deleteMatching(ownedDocument(fileMd5, userId));
    }

    private Query ownedDocument(String fileMd5, String userId) {
        return Query.of(q -> q.bool(b -> b
                .filter(f -> f.term(t -> t.field("fileMd5").value(fileMd5)))
                .filter(f -> f.term(t -> t.field("userId").value(userId)))));
    }

    private void deleteMatching(Query query) {
        try {
            DeleteByQueryRequest request = DeleteByQueryRequest.of(d -> d
                    .index("knowledge_base").query(query).refresh(true)
            );
            DeleteByQueryResponse result = esClient.deleteByQuery(request);
            // delete-by-query 可在 HTTP 成功时报告部分失败，此时不能继续追加新索引。
            if (Boolean.TRUE.equals(result.timedOut()) || !result.failures().isEmpty()
                    || (result.versionConflicts() != null && result.versionConflicts() > 0)) {
                throw new IllegalStateException("Elasticsearch 未完整删除文档");
            }
        } catch (Exception e) {
            throw new RuntimeException("删除文档失败", e);
        }
    }

    public long countByFileMd5AndUserId(String fileMd5, String userId) {
        try {
            return esClient.count(c -> c.index("knowledge_base").query(ownedDocument(fileMd5, userId))).count();
        } catch (Exception e) {
            throw new RuntimeException("统计文档失败", e);
        }
    }
}
