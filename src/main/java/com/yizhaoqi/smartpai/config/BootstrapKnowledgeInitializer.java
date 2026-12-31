package com.yizhaoqi.smartpai.config;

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
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.tika.exception.TikaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 启动时导入内置知识库文档，确保新环境首次启动即可进行 RAG 问答。
 */
@Component
@Order(3)
@ConditionalOnProperty(name = "knowledge.bootstrap.enabled", havingValue = "true", matchIfMissing = true)
public class BootstrapKnowledgeInitializer implements CommandLineRunner {

    private static final Logger logger = LoggerFactory.getLogger(BootstrapKnowledgeInitializer.class);

    private final DocumentService documentService;
    private final ParseService parseService;
    private final VectorizationService vectorizationService;
    private final ElasticsearchService elasticsearchService;
    private final FileUploadRepository fileUploadRepository;
    private final DocumentVectorRepository documentVectorRepository;
    private final MinioClient minioClient;
    private final UserRepository userRepository;

    @Value("${knowledge.bootstrap.path:docs/paismart.pdf}")
    private String bootstrapDocumentPath;

    @Value("${knowledge.bootstrap.org-tag:default}")
    private String bootstrapOrgTag;

    @Value("${knowledge.bootstrap.public:true}")
    private boolean bootstrapPublic;

    @Value("${knowledge.bootstrap.user-id:system-bootstrap}")
    private String bootstrapUserId;

    @Value("${minio.bucketName:uploads}")
    private String minioBucketName;

    @Value("${admin.bootstrap.username:}")
    private String adminUsername;

    public BootstrapKnowledgeInitializer(DocumentService documentService,
                                         ParseService parseService,
                                         VectorizationService vectorizationService,
                                         ElasticsearchService elasticsearchService,
                                         FileUploadRepository fileUploadRepository,
                                         DocumentVectorRepository documentVectorRepository,
                                         MinioClient minioClient,
                                         UserRepository userRepository) {
        this.documentService = documentService;
        this.parseService = parseService;
        this.vectorizationService = vectorizationService;
        this.elasticsearchService = elasticsearchService;
        this.fileUploadRepository = fileUploadRepository;
        this.documentVectorRepository = documentVectorRepository;
        this.minioClient = minioClient;
        this.userRepository = userRepository;
    }

    @Override
    public void run(String... args) throws Exception {
        Path documentPath = resolveDocumentPath();
        if (!Files.isRegularFile(documentPath)) {
            logger.warn("启动知识库文档不存在，跳过导入: {}", documentPath);
            return;
        }

        String fileName = documentPath.getFileName().toString();
        String fileMd5 = calculateMd5(documentPath);
        long totalSize = Files.size(documentPath);
        String ownerUserId = resolveOwnerUserId();

        cleanupBootstrapHistory(fileName, fileMd5, ownerUserId);

        if (shouldSkipImport(fileMd5, fileName, ownerUserId)) {
            return;
        }

        documentService.cleanupBootstrapDocument(fileMd5, ownerUserId);
        importBootstrapDocument(documentPath, fileMd5, fileName, totalSize, ownerUserId);
    }

    private void cleanupBootstrapHistory(String fileName, String currentFileMd5, String ownerUserId) {
        List<FileUpload> bootstrapHistory = fileUploadRepository.findByUserIdAndFileNameOrderByCreatedAtDesc(ownerUserId, fileName);
        if (bootstrapHistory.isEmpty()) {
            return;
        }

        // 历史表没有记录内置来源。不同摘要的同名记录也可能是管理员手动上传，不能当作旧版本清理。
        List<FileUpload> duplicates = bootstrapHistory.stream()
                .filter(file -> currentFileMd5.equals(file.getFileMd5()))
                .skip(1)
                .toList();
        if (!duplicates.isEmpty()) {
            fileUploadRepository.deleteAll(duplicates);
        }
    }

    private boolean shouldSkipImport(String fileMd5, String fileName, String ownerUserId) {
        Optional<FileUpload> existingFile = fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(fileMd5, ownerUserId);
        if (existingFile.isEmpty()) {
            return false;
        }

        FileUpload fileUpload = existingFile.get();
        boolean metadataMatches = fileName.equals(fileUpload.getFileName())
                && bootstrapOrgTag.equals(fileUpload.getOrgTag())
                && bootstrapPublic == fileUpload.isPublic()
                && fileUpload.getStatus() == FileUpload.STATUS_COMPLETED;
        if (!metadataMatches) {
            // 同一用户只能有一个同摘要记录，不能把普通上传的私有文件改成公开内置文档。
            logger.warn("现有上传归属或权限与内置配置不符，保留原文件并跳过导入: fileMd5={}", fileMd5);
            return true;
        }

        long fileRecordCount = fileUploadRepository.countByFileMd5AndUserId(fileMd5, ownerUserId);
        long vectorCount = documentVectorRepository.countByFileMd5AndUserId(fileMd5, ownerUserId);
        long pageAwareVectorCount = documentVectorRepository.countByFileMd5AndUserIdAndPageNumberIsNotNull(fileMd5, ownerUserId);
        long esCount = elasticsearchService.countByFileMd5AndUserId(fileMd5, ownerUserId);
        boolean pageMetadataReady = !fileName.toLowerCase().endsWith(".pdf") || pageAwareVectorCount > 0;
        if (vectorCount > 0 && esCount > 0 && pageMetadataReady && fileRecordCount == 1) {
            logger.info("启动知识库文档已完成导入，跳过重复处理: fileName={}, fileMd5={}", fileName, fileMd5);
            return true;
        }

        logger.info("启动知识库文档数据不完整或存在重复记录，准备重新导入: fileMd5={}, fileRecords={}, vectors={}, pageAwareVectors={}, esDocs={}",
                fileMd5, fileRecordCount, vectorCount, pageAwareVectorCount, esCount);
        return false;
    }

    private void importBootstrapDocument(Path documentPath, String fileMd5, String fileName, long totalSize, String ownerUserId)
            throws IOException, TikaException {
        logger.info("开始导入启动知识库文档: path={}, fileMd5={}", documentPath, fileMd5);

        uploadToMinio(documentPath, fileMd5);

        try (InputStream inputStream = Files.newInputStream(documentPath)) {
            parseService.parseAndSave(fileMd5, inputStream, ownerUserId, bootstrapOrgTag, bootstrapPublic);
        } catch (Exception e) {
            documentService.cleanupBootstrapDocument(fileMd5, ownerUserId);
            throw e;
        }

        try {
            vectorizationService.vectorize(fileMd5, ownerUserId, bootstrapOrgTag, bootstrapPublic, bootstrapUserId);

            FileUpload fileUpload = fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(fileMd5, ownerUserId)
                    .orElseGet(FileUpload::new);
            fileUpload.setFileMd5(fileMd5);
            fileUpload.setFileName(fileName);
            fileUpload.setTotalSize(totalSize);
            fileUpload.setStatus(FileUpload.STATUS_COMPLETED);
            fileUpload.setUserId(ownerUserId);
            fileUpload.setOrgTag(bootstrapOrgTag);
            fileUpload.setPublic(bootstrapPublic);
            fileUpload.setMergedAt(LocalDateTime.now());
            // 内置导入在 Flyway 之后运行。vectorize 已拒绝空切片，成功后无需再次查询切片或回写用量。
            if (fileUpload.getVectorizationStatus() == null) {
                boolean hasUsage = fileUpload.getActualEmbeddingTokens() != null || fileUpload.getActualChunkCount() != null;
                fileUpload.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_COMPLETED);
                fileUpload.setVectorizationErrorMessage(hasUsage ? null : "历史数据未统计实际 Tokens，可按需重试以回写实际向量化结果");
            }
            fileUploadRepository.save(fileUpload);

            logger.info("启动知识库文档导入完成: fileName={}, fileMd5={}", fileName, fileMd5);
        } catch (Exception e) {
            documentService.cleanupBootstrapDocument(fileMd5, ownerUserId);
            throw e;
        }
    }

    private void uploadToMinio(Path documentPath, String fileMd5) throws IOException {
        String objectName = "merged/" + fileMd5;
        String contentType = Files.probeContentType(documentPath);
        if (contentType == null || contentType.isBlank()) {
            contentType = "application/pdf";
        }
        try (InputStream inputStream = Files.newInputStream(documentPath)) {
            minioClient.putObject(
                    PutObjectArgs.builder()
                            .bucket(minioBucketName)
                            .object(objectName)
                            .stream(inputStream, Files.size(documentPath), -1)
                            .contentType(contentType)
                            .build()
            );
            logger.info("启动知识库文档已写入 MinIO: bucket={}, object={}", minioBucketName, objectName);
        } catch (Exception e) {
            throw new RuntimeException("写入 MinIO 失败", e);
        }
    }

    private String resolveOwnerUserId() {
        Optional<User> adminUser = findAdminUser();
        if (adminUser.isPresent()) {
            String ownerUserId = String.valueOf(adminUser.get().getId());
            logger.info("启动知识库文档归属管理员账号: username={}, userId={}",
                    adminUser.get().getUsername(), ownerUserId);
            return ownerUserId;
        }

        logger.warn("未找到管理员账号，启动知识库文档回退使用 userId={}", bootstrapUserId);
        return bootstrapUserId;
    }

    private Optional<User> findAdminUser() {
        if (adminUsername != null && !adminUsername.isBlank()) {
            Optional<User> configuredAdmin = userRepository.findByUsername(adminUsername)
                    .filter(user -> User.Role.ADMIN.equals(user.getRole()));
            if (configuredAdmin.isPresent()) {
                return configuredAdmin;
            }
        }

        return userRepository.findAll().stream()
                .filter(user -> User.Role.ADMIN.equals(user.getRole()))
                .findFirst();
    }

    private Path resolveDocumentPath() {
        Path path = Path.of(bootstrapDocumentPath);
        if (path.isAbsolute()) {
            return path.normalize();
        }
        return Path.of(System.getProperty("user.dir")).resolve(path).normalize();
    }

    private String calculateMd5(Path documentPath) throws IOException {
        try (InputStream inputStream = Files.newInputStream(documentPath)) {
            return DigestUtils.md5Hex(inputStream);
        }
    }
}
