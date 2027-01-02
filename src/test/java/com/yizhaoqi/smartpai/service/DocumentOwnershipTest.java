package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.config.KafkaConfig;
import com.yizhaoqi.smartpai.consumer.FileProcessingConsumer;
import com.yizhaoqi.smartpai.controller.DocumentController;
import com.yizhaoqi.smartpai.model.ChunkInfo;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.ChunkInfoRepository;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(showSql = false)
@Import({DocumentController.class, DocumentService.class, FileProcessingConsumer.class,
        VectorizationService.class, ElasticsearchService.class})
class DocumentOwnershipTest {
    private static final String MD5 = "a".repeat(32);

    @Autowired DocumentController controller;
    @Autowired DocumentService documents;
    @Autowired FileProcessingConsumer consumer;
    @Autowired FileUploadRepository files;
    @Autowired DocumentVectorRepository vectors;
    @Autowired ChunkInfoRepository chunks;
    @Autowired EntityManager em;

    @MockitoBean ElasticsearchClient es;
    @MockitoBean MinioClient minio;
    @MockitoBean StringRedisTemplate redis;
    @MockitoBean UploadService uploads;
    @MockitoBean ParseService parser;
    @MockitoBean EmbeddingClient embeddings;
    @MockitoBean KafkaTemplate<String, Object> kafka;
    @MockitoBean KafkaConfig kafkaConfig;
    @MockitoBean OrgTagCacheService tags;
    @MockitoBean ChatHandler chat;
    @MockitoBean JwtUtils jwt;

    @BeforeEach
    void setUp() throws Exception {
        when(es.deleteByQuery(any(DeleteByQueryRequest.class))).thenReturn(DeleteByQueryResponse.of(r -> r.deleted(1L).timedOut(false)));
        saveUpload("1");
        saveUpload("2");
        ChunkInfo chunk = new ChunkInfo();
        chunk.setFileMd5(MD5);
        chunk.setChunkMd5(MD5);
        chunk.setStoragePath("chunks/" + MD5 + "/0");
        chunks.saveAndFlush(chunk);
        em.clear();
    }

    @Test
    void onlyLastOwnerReleasesSharedObjectsAndChunkMetadata() throws Exception {
        assertThat(controller.deleteDocument(MD5, "1", "USER", null).getStatusCode().value()).isEqualTo(200);
        em.clear();
        assertThat(files.findByUserId("1")).isEmpty();
        assertThat(files.findByUserId("2")).hasSize(1);
        assertThat(vectors.findAll()).extracting(DocumentVector::getUserId).containsExactly("2");
        assertThat(chunks.count()).isOne();
        verifyNoInteractions(minio, redis);
        var query = ArgumentCaptor.forClass(DeleteByQueryRequest.class);
        verify(es).deleteByQuery(query.capture());
        assertThat(query.getValue().query().bool().filter())
                .extracting(q -> q.term().field() + "=" + q.term().value().stringValue())
                .containsExactlyInAnyOrder("fileMd5=" + MD5, "userId=1");

        assertThat(controller.deleteDocument(MD5, "2", "USER", null).getStatusCode().value()).isEqualTo(200);
        em.clear();
        assertThat(files.count()).isZero();
        assertThat(vectors.count()).isZero();
        assertThat(chunks.count()).isZero();
        verify(minio).removeObject(argThat(arg -> arg.object().equals("merged/" + MD5)
                && arg.bucket().equals("test-bucket")));
        verify(minio).removeObject(argThat(arg -> arg.object().equals("chunks/" + MD5 + "/0")));
        verify(uploads).deleteFileMark(MD5, "1");
        verify(uploads).deleteFileMark(MD5, "2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void cachedPdfStillChecksAccessAndIsInvalidatedOnlyAfterLastOwnerDeletesIt() {
        FileUpload first = files.findByUserId("1").get(0);
        first.setFileName("first.pdf");
        first.setOrgTag(null);
        FileUpload second = files.findByUserId("2").get(0);
        second.setFileName("second.pdf");
        files.flush();
        String prefix = "preview:pdf:single-page:" + MD5 + ":";
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(prefix + "1")).thenReturn("AQID", "BAUG");
        when(redis.keys(prefix + "*")).thenReturn(Set.of(prefix + "1"));

        var allowed = controller.previewPdfPage(MD5, 1, "1", null, "1");
        assertThat(allowed.getHeaders().getFirst("X-Preview-Cache")).isEqualTo("HIT");
        assertThat((byte[]) allowed.getBody()).containsExactly(1, 2, 3);
        assertThat(controller.previewPdfPage(MD5, 1, "2", null, "1").getStatusCode().value()).isEqualTo(404);
        documents.deleteDocument(MD5, "1");
        assertThat((byte[]) controller.previewPdfPage(MD5, 1, "2", null, "2").getBody()).containsExactly(1, 2, 3);
        verify(values).get(prefix + "1");

        documents.deleteDocument(MD5, "2");
        verify(redis).delete(Set.of(prefix + "1"));
        // 模拟重新上传同一摘要，旧本地页不能盖过 Redis 新回填的内容。
        saveUpload("2");
        assertThat(documents.getPdfSinglePagePreview(files.findByUserId("2").get(0), 1).content())
                .containsExactly(4, 5, 6);
    }

    @Test
    void missingOwnerCannotDeleteAnotherUsersUpload() {
        assertThat(controller.deleteDocument(MD5, "3", "USER", null).getStatusCode().value()).isEqualTo(404);
        assertThat(files.count()).isEqualTo(2);
        verifyNoInteractions(es, minio, redis);
    }

    @Test
    void explicitOwnerSelectsOnlyTheVisibleUploadAndRequiresAnAdminForCrossOwnerDelete() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String route = "/api/v1/documents/";
        mvc.perform(get(route + "preview").param("fileMd5", MD5).param("fileName", "1.txt")
                .param("ownerId", "1")).andExpect(status().isNotFound());
        mvc.perform(delete(route + MD5).requestAttr("userId", "1").requestAttr("role", "USER")
                .param("ownerId", "2")).andExpect(status().isForbidden());
        assertThat(files.count()).isEqualTo(2);
        mvc.perform(delete(route + MD5).requestAttr("userId", "1").requestAttr("role", "ADMIN")
                .param("ownerId", "2")).andExpect(status().isOk());
        assertThat(files.findAll()).extracting(FileUpload::getUserId).containsExactly("1");
        verifyNoInteractions(minio);
    }

    @Test
    void failedDispatchIsRetryableButCannotOverwriteCompletedWork() {
        FileUpload first = files.findByUserId("1").get(0);
        FileUpload second = files.findByUserId("2").get(0);
        first.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_PROCESSING);
        second.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_COMPLETED);
        assertThat(files.failPendingDispatch(first.getId(), "failed")).isOne();
        assertThat(files.failPendingDispatch(second.getId(), "failed")).isZero();
        assertThat(files.findById(first.getId()).orElseThrow().getVectorizationStatus()).isEqualTo("FAILED");
        assertThat(files.findById(second.getId()).orElseThrow().getVectorizationStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void failedBootstrapImportLeavesOtherOwnersIntactEvenBeforeSavingItsOwnFile() {
        saveVector("bootstrap", "partial");
        em.flush();
        documents.cleanupBootstrapDocument(MD5, "bootstrap");
        em.clear();
        assertThat(files.count()).isEqualTo(2);
        assertThat(vectors.findAll()).extracting(DocumentVector::getUserId).containsExactlyInAnyOrder("1", "2");
        verifyNoInteractions(minio, redis);
    }

    @Test
    void failedIndexCleanupDoesNotProceedWithDeletionOrNewIndex() throws Exception {
        when(es.deleteByQuery(any(DeleteByQueryRequest.class))).thenThrow(new IOException("ES unavailable"));
        assertThat(controller.deleteDocument(MD5, "2", "USER", null).getStatusCode().value()).isEqualTo(500);
        verifyNoInteractions(minio, redis);
        assertThat(files.count()).isEqualTo(2);
        assertThat(vectors.count()).isEqualTo(2);
        doAnswer(call -> saveVector("2", "new")).when(parser)
                .parseAndSave(eq(MD5), any(), eq("2"), eq("team2"), eq(true));
        when(embeddings.embedWithUsage(List.of("new"), "2", EmbeddingClient.UsageType.UPLOAD))
                .thenReturn(new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1}), 4, "test"));
        assertThat(controller.reindexDocument(MD5, "2", "USER", null).getStatusCode().value()).isEqualTo(500);
        verify(embeddings).embedWithUsage(List.of("new"), "2", EmbeddingClient.UsageType.UPLOAD);
        verify(es, never()).bulk(any(BulkRequest.class));
    }

    @Test
    void emptyParseDoesNotRemoveTheExistingIndexOrClaimSuccess() {
        assertThat(controller.reindexDocument(MD5, "1", "USER", null).getStatusCode().value()).isEqualTo(500);
        verifyNoInteractions(embeddings, es);
    }

    @Test
    void failedReindexRollsBackChunksBeforePersistingFailureForOnlyTheOwner() throws Exception {
        TestTransaction.flagForCommit();
        TestTransaction.end();
        try {
            when(uploads.getMergedFileStream(MD5)).thenReturn(mock(GetObjectResponse.class));
            doThrow(new IOException("parse interrupted")).when(parser)
                    .parseAndSave(eq(MD5), any(), eq("1"), eq("team1"), eq(false));
            assertThat(controller.reindexDocument(MD5, "1", "USER", null).getStatusCode().value()).isEqualTo(500);
            FileUpload failed = files.findByUserId("1").get(0);
            assertThat(failed.getVectorizationStatus()).isEqualTo("FAILED");
            assertThat(failed.getVectorizationErrorMessage()).isEqualTo("parse interrupted");
            assertThat(files.findByUserId("2").get(0).getVectorizationStatus()).isEqualTo("PENDING");
            assertThat(vectors.count()).isEqualTo(2);
            verifyNoInteractions(es, embeddings);
        } finally {
            vectors.deleteByFileMd5(MD5);
            chunks.deleteByFileMd5(MD5);
            files.deleteByFileMd5AndUserId(MD5, "1");
            files.deleteByFileMd5AndUserId(MD5, "2");
        }
    }

    @Test
    void uploadRedeliveryRebuildsOnlyOwnersChunksOnceAndUsesStoredPermissions() throws Exception {
        when(uploads.getMergedFileStream(MD5)).thenReturn(mock(GetObjectResponse.class));
        doAnswer(call -> saveVector("1", "new")).when(parser)
                .parseAndSave(eq(MD5), any(), eq("1"), eq("team1"), eq(false));
        when(embeddings.embedWithUsage(List.of("new"), "1", EmbeddingClient.UsageType.UPLOAD))
                .thenReturn(new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1}), 4, "test"));
        when(es.bulk(any(BulkRequest.class))).thenReturn(BulkResponse.of(r -> r.errors(false).took(1).items(List.of())));
        var task = new FileProcessingTask(MD5, "expired", "1.txt", "1", "stale", true,
                FileProcessingTask.TASK_TYPE_UPLOAD_PROCESS, "1");

        consumer.processTask(task);
        em.flush();
        em.clear();
        consumer.processTask(task);
        em.flush();
        em.clear();

        verify(embeddings).embedWithUsage(List.of("new"), "1", EmbeddingClient.UsageType.UPLOAD);
        verify(es).bulk(argThat((BulkRequest request) -> request.refresh() == Refresh.WaitFor));
        assertThat(vectors.findAll()).extracting(DocumentVector::getTextContent)
                .containsExactlyInAnyOrder("new", "old2");
        assertThat(files.findByUserId("1").get(0).getActualEmbeddingTokens()).isEqualTo(4);
        assertThat(files.findByUserId("2").get(0).getVectorizationStatus()).isEqualTo("PENDING");
    }

    @Test
    void explicitMissingDigestDoesNotFallBackToAnotherPublicFileWithSameName() {
        assertThat(controller.previewFileByName("2.txt", "b".repeat(32), null, null, null, null)
                .getStatusCode().value()).isEqualTo(404);
        verifyNoInteractions(minio);
    }

    @Test
    void legacyDownloadSignsOnlyTheAccessibleUploadsName() throws Exception {
        ErrorResponse missing = new ErrorResponse("NoSuchKey", "missing", null, null, null, null, null);
        when(minio.statObject(any(StatObjectArgs.class)))
                .thenThrow(new ErrorResponseException(missing, null, null)).thenReturn(null);
        when(minio.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class))).thenReturn("download");
        when(uploads.transToPublicUrl("download")).thenReturn("download");
        assertThat(controller.downloadFileByMd5(MD5, null, null, null).getStatusCode().value()).isEqualTo(200);
        verify(minio).getPresignedObjectUrl(argThat(a -> "merged/2.txt".equals(a.object())));
    }

    @Test
    void textPreviewFailureDoesNotExposeStorageExceptionAsContent() throws Exception {
        when(minio.getObject(any(GetObjectArgs.class))).thenThrow(new IOException("storage failure"));
        assertThat(controller.previewFileByName("2.txt", MD5, null, null, null, null)
                .getStatusCode().value()).isEqualTo(500);
    }

    @Test
    void previewPreservesUtf8BoundaryAndOnlyReadsOneByteBeyondTheLimit() throws Exception {
        String prefix = "x".repeat(10239);
        byte[] bytes = (prefix + "眼镜".repeat(3000)).getBytes(StandardCharsets.UTF_8);
        ByteArrayInputStream source = new ByteArrayInputStream(bytes);
        when(minio.getObject(any(GetObjectArgs.class)))
                .thenReturn(new GetObjectResponse(null, null, null, null, source));
        var response = controller.previewFileByName("2.txt", null, null, null, null, null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        Map<?, ?> data = (Map<?, ?>) ((Map<?, ?>) response.getBody()).get("data");
        assertThat(data.get("content")).isEqualTo(prefix + "\n... (内容已截断，仅显示前10KB)");
        assertThat(bytes.length - source.available()).isEqualTo(10241);
    }

    private void saveUpload(String owner) {
        FileUpload file = new FileUpload();
        file.setUserId(owner);
        file.setFileMd5(MD5);
        file.setFileName(owner + ".txt");
        file.setPublic("2".equals(owner));
        file.setOrgTag("team" + owner);
        file.setStatus(FileUpload.STATUS_COMPLETED);
        file.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_PENDING);
        files.save(file);
        saveVector(owner, "old" + owner);
    }

    private DocumentVector saveVector(String owner, String content) {
        DocumentVector vector = new DocumentVector();
        vector.setFileMd5(MD5);
        vector.setUserId(owner);
        vector.setTextContent(content);
        vector.setChunkId(0);
        return vectors.save(vector);
    }
}
