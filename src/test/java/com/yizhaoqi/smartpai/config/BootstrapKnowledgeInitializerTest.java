package com.yizhaoqi.smartpai.config;

import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.DocumentService;
import com.yizhaoqi.smartpai.service.ElasticsearchService;
import com.yizhaoqi.smartpai.service.ParseService;
import com.yizhaoqi.smartpai.service.VectorizationService;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BootstrapKnowledgeInitializerTest {

    @Mock
    private DocumentService documentService;

    @Mock
    private ParseService parseService;

    @Mock
    private VectorizationService vectorizationService;

    @Mock
    private EmbeddingClient embeddings;

    @InjectMocks
    private VectorizationService realVectorization;

    @Mock
    private ElasticsearchService elasticsearchService;

    @Mock
    private FileUploadRepository fileUploadRepository;

    @Mock
    private DocumentVectorRepository documentVectorRepository;

    @Mock
    private MinioClient minioClient;

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private BootstrapKnowledgeInitializer initializer;

    @TempDir
    Path tempDir;

    @Test
    void doesNotDeleteAnUnmarkedUploadWithTheSameName() throws Exception {
        configureInitializer(createPdfLikeFile("paismart.pdf", "new"));
        mockAdminUser(1L, "admin");
        FileUpload unmarked = new FileUpload();
        unmarked.setUserId("1");
        unmarked.setFileName("paismart.pdf");
        unmarked.setFileMd5("a".repeat(32));
        when(fileUploadRepository.findByUserIdAndFileNameOrderByCreatedAtDesc("1", "paismart.pdf"))
                .thenReturn(List.of(unmarked));
        initializer.run();
        verify(documentService, never()).cleanupBootstrapDocument(unmarked.getFileMd5(), "1");
    }

    @Test
    void doesNotOverwriteAnotherPrivateUploadWithTheSameDigest() throws Exception {
        Path pdf = createPdfLikeFile("paismart.pdf", "current");
        String digest = md5For(pdf);
        configureInitializer(pdf);
        mockAdminUser(1L, "admin");
        FileUpload privateFile = new FileUpload();
        privateFile.setFileName("private.pdf");
        privateFile.setFileMd5(digest);
        privateFile.setUserId("1");
        when(fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(digest, "1"))
                .thenReturn(Optional.of(privateFile));
        initializer.run();
        verify(documentService, never()).cleanupBootstrapDocument(digest, "1");
        verify(fileUploadRepository, never()).save(any(FileUpload.class));
    }

    @Test
    void shouldSkipWhenBootstrapDocumentAlreadyReady() throws Exception {
        Path pdfPath = createPdfLikeFile("paismart.pdf", "paismart ready");
        String fileMd5 = md5For(pdfPath);

        FileUpload existingFile = new FileUpload();
        existingFile.setFileMd5(fileMd5);
        existingFile.setFileName("paismart.pdf");
        existingFile.setOrgTag("default");
        existingFile.setPublic(true);
        existingFile.setStatus(1);
        existingFile.setUserId("1");

        configureInitializer(pdfPath);
        mockAdminUser(1L, "admin");
        when(fileUploadRepository.findByUserIdAndFileNameOrderByCreatedAtDesc("1", "paismart.pdf"))
                .thenReturn(Collections.emptyList());
        when(fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(fileMd5, "1"))
                .thenReturn(Optional.of(existingFile));
        when(fileUploadRepository.countByFileMd5AndUserId(fileMd5, "1")).thenReturn(1L);
        when(documentVectorRepository.countByFileMd5AndUserId(fileMd5, "1")).thenReturn(2L);
        when(documentVectorRepository.countByFileMd5AndUserIdAndPageNumberIsNotNull(fileMd5, "1")).thenReturn(2L);
        when(elasticsearchService.countByFileMd5AndUserId(fileMd5, "1")).thenReturn(2L);

        initializer.run();

        verify(parseService, never()).parseAndSave(anyString(), any(), anyString(), anyString(), anyBoolean());
        verify(vectorizationService, never()).vectorize(anyString(), anyString(), anyString(), anyBoolean(), anyString());
        verify(fileUploadRepository, never()).save(any(FileUpload.class));
        verify(minioClient, never()).putObject(any(PutObjectArgs.class));
    }

    @Test
    void shouldImportWhenBootstrapDocumentMissing() throws Exception {
        Path pdfPath = createPdfLikeFile("paismart.pdf", "paismart import");
        String fileMd5 = md5For(pdfPath);

        configureInitializer(pdfPath);
        mockAdminUser(1L, "admin");
        when(fileUploadRepository.findByUserIdAndFileNameOrderByCreatedAtDesc("1", "paismart.pdf"))
                .thenReturn(Collections.emptyList());
        when(fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(fileMd5, "1"))
                .thenReturn(Optional.empty());

        initializer.run();

        verify(minioClient).putObject(any(PutObjectArgs.class));
        verify(parseService).parseAndSave(anyString(), any(), anyString(), anyString(), anyBoolean());
        verify(vectorizationService).vectorize(fileMd5, "1", "default", true, "system-bootstrap");
        verifyNoMoreInteractions(vectorizationService);
        verifyNoInteractions(documentVectorRepository);

        ArgumentCaptor<FileUpload> captor = ArgumentCaptor.forClass(FileUpload.class);
        verify(fileUploadRepository).save(captor.capture());

        FileUpload savedFile = captor.getValue();
        assertEquals(fileMd5, savedFile.getFileMd5());
        assertEquals("paismart.pdf", savedFile.getFileName());
        assertEquals("1", savedFile.getUserId());
        assertEquals("default", savedFile.getOrgTag());
        assertTrue(savedFile.isPublic());
        assertEquals("COMPLETED", savedFile.getVectorizationStatus());
        assertEquals("历史数据未统计实际 Tokens，可按需重试以回写实际向量化结果",
                savedFile.getVectorizationErrorMessage());
        assertNull(savedFile.getActualEmbeddingTokens());
        assertNull(savedFile.getActualChunkCount());
    }

    @ParameterizedTest
    @CsvSource({
            ",0,,COMPLETED,",
            ",,0,COMPLETED,",
            ",,,COMPLETED,历史数据未统计实际 Tokens，可按需重试以回写实际向量化结果",
            "PROCESSING,0,,PROCESSING,旧信息"
    })
    void importRespectsExistingStatusAndNeverChangesUsage(String status, Long actualTokens, Integer actualChunks,
            String expectedStatus, String expectedMessage) throws Exception {
        Path pdf = createPdfLikeFile("paismart.pdf", "import");
        String digest = md5For(pdf);
        configureInitializer(pdf);
        mockAdminUser(1L, "admin");
        FileUpload existing = new FileUpload();
        existing.setVectorizationStatus(status);
        existing.setVectorizationErrorMessage("旧信息");
        existing.setActualEmbeddingTokens(actualTokens);
        existing.setActualChunkCount(actualChunks);
        existing.setEstimatedEmbeddingTokens(8L);
        existing.setEstimatedChunkCount(1);
        when(fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(digest, "1"))
                .thenReturn(Optional.empty()).thenReturn(Optional.of(existing));

        initializer.run();

        verify(vectorizationService).vectorize(digest, "1", "default", true, "system-bootstrap");
        verifyNoMoreInteractions(vectorizationService);
        verifyNoInteractions(documentVectorRepository);
        verify(fileUploadRepository).save(existing);
        assertEquals(expectedStatus, existing.getVectorizationStatus());
        assertEquals(expectedMessage, existing.getVectorizationErrorMessage());
        assertEquals(actualTokens, existing.getActualEmbeddingTokens());
        assertEquals(actualChunks, existing.getActualChunkCount());
        assertEquals(8L, existing.getEstimatedEmbeddingTokens());
        assertEquals(1, existing.getEstimatedChunkCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void realVectorizationRequiresChunksAndDoesNotRequeryAfterSuccess(boolean hasChunks) throws Exception {
        Path pdf = createPdfLikeFile("paismart.pdf", "real vectorization");
        String digest = md5For(pdf);
        configureInitializer(pdf);
        mockAdminUser(1L, "admin");
        ReflectionTestUtils.setField(initializer, "vectorizationService", realVectorization);
        DocumentVector chunk = new DocumentVector();
        chunk.setChunkId(0);
        chunk.setTextContent("test");
        when(documentVectorRepository.findByFileMd5AndUserIdOrderByChunkIdAsc(digest, "1"))
                .thenReturn(hasChunks ? List.of(chunk) : List.of());
        if (hasChunks) {
            when(embeddings.embedWithUsage(List.of("test"), "system-bootstrap", EmbeddingClient.UsageType.UPLOAD))
                    .thenReturn(new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1}), 1, "test"));

            initializer.run();

            verify(embeddings).embedWithUsage(List.of("test"), "system-bootstrap", EmbeddingClient.UsageType.UPLOAD);
            verifyNoMoreInteractions(embeddings);
            ArgumentCaptor<FileUpload> saved = ArgumentCaptor.forClass(FileUpload.class);
            verify(fileUploadRepository).save(saved.capture());
            assertEquals("COMPLETED", saved.getValue().getVectorizationStatus());
            assertNull(saved.getValue().getActualEmbeddingTokens());
            assertNull(saved.getValue().getActualChunkCount());
        } else {
            var failure = assertThrows(RuntimeException.class, initializer::run);
            assertTrue(failure.getMessage().contains("文档没有可向量化的文本切片"));
            verifyNoInteractions(embeddings, elasticsearchService);
            verify(fileUploadRepository, never()).save(any(FileUpload.class));
        }
        verify(documentVectorRepository).findByFileMd5AndUserIdOrderByChunkIdAsc(digest, "1");
        verifyNoMoreInteractions(documentVectorRepository);
        // 保留原有导入前清理，只有失败时才会再次清理。
        verify(documentService, times(hasChunks ? 1 : 2)).cleanupBootstrapDocument(digest, "1");
    }

    @Test
    void failedVectorizationDoesNotSaveAnUploadOrInferSuccessFromParsedChunks() throws Exception {
        Path pdf = createPdfLikeFile("paismart.pdf", "failed");
        String digest = md5For(pdf);
        configureInitializer(pdf);
        mockAdminUser(1L, "admin");
        doThrow(new IllegalStateException("向量化失败")).when(vectorizationService)
                .vectorize(digest, "1", "default", true, "system-bootstrap");

        assertThrows(IllegalStateException.class, initializer::run);

        verify(fileUploadRepository, never()).save(any(FileUpload.class));
        verify(documentVectorRepository, never()).countByFileMd5AndUserId(anyString(), anyString());
    }

    @Test
    void shouldDeleteDuplicateBootstrapRecordsBeforeSkippingImport() throws Exception {
        Path pdfPath = createPdfLikeFile("paismart.pdf", "paismart duplicate");
        String fileMd5 = md5For(pdfPath);

        FileUpload newest = new FileUpload();
        newest.setId(1L);
        newest.setFileMd5(fileMd5);
        newest.setFileName("paismart.pdf");
        newest.setOrgTag("default");
        newest.setPublic(true);
        newest.setStatus(1);
        newest.setUserId("1");

        FileUpload duplicate = new FileUpload();
        duplicate.setId(2L);
        duplicate.setFileMd5(fileMd5);
        duplicate.setFileName("paismart.pdf");
        duplicate.setOrgTag("default");
        duplicate.setPublic(true);
        duplicate.setStatus(1);
        duplicate.setUserId("1");

        configureInitializer(pdfPath);
        mockAdminUser(1L, "admin");
        when(fileUploadRepository.findByUserIdAndFileNameOrderByCreatedAtDesc("1", "paismart.pdf"))
                .thenReturn(List.of(newest, duplicate));
        when(fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(fileMd5, "1"))
                .thenReturn(Optional.of(newest));
        when(fileUploadRepository.countByFileMd5AndUserId(fileMd5, "1")).thenReturn(1L);
        when(documentVectorRepository.countByFileMd5AndUserId(fileMd5, "1")).thenReturn(2L);
        when(documentVectorRepository.countByFileMd5AndUserIdAndPageNumberIsNotNull(fileMd5, "1")).thenReturn(2L);
        when(elasticsearchService.countByFileMd5AndUserId(fileMd5, "1")).thenReturn(2L);

        initializer.run();

        verify(fileUploadRepository).deleteAll(List.of(duplicate));
        verify(parseService, never()).parseAndSave(anyString(), any(), anyString(), anyString(), anyBoolean());
        verify(vectorizationService, never()).vectorize(anyString(), anyString(), anyString(), anyBoolean(), anyString());
    }

    private void configureInitializer(Path pdfPath) {
        ReflectionTestUtils.setField(initializer, "bootstrapDocumentPath", pdfPath.toString());
        ReflectionTestUtils.setField(initializer, "bootstrapOrgTag", "default");
        ReflectionTestUtils.setField(initializer, "bootstrapPublic", true);
        ReflectionTestUtils.setField(initializer, "bootstrapUserId", "system-bootstrap");
        ReflectionTestUtils.setField(initializer, "minioBucketName", "uploads");
        ReflectionTestUtils.setField(initializer, "adminUsername", "admin");
    }

    private Path createPdfLikeFile(String fileName, String content) throws IOException {
        Path path = tempDir.resolve(fileName);
        Files.writeString(path, content);
        return path;
    }

    private String md5For(Path path) {
        return (String) ReflectionTestUtils.invokeMethod(initializer, "calculateMd5", path);
    }

    private void mockAdminUser(Long id, String username) {
        User adminUser = new User();
        adminUser.setId(id);
        adminUser.setUsername(username);
        adminUser.setRole(User.Role.ADMIN);
        when(userRepository.findByUsername(username)).thenReturn(Optional.of(adminUser));
    }
}
