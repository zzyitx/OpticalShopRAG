package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.KafkaConfig;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.ChunkInfoRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 文档管理服务类
 * 负责文档的删除等管理操作
 */
@Service
public class DocumentService {

    public record PdfSinglePagePreview(byte[] content, boolean cacheHit) {}
    private record InMemoryPdfPreviewCache(byte[] content, long expiresAtMillis) {}

    private static final Logger logger = LoggerFactory.getLogger(DocumentService.class);
    private static final String PDF_SINGLE_PAGE_CACHE_PREFIX = "preview:pdf:single-page:";
    private static final long PDF_SINGLE_PAGE_CACHE_TTL_MINUTES = 30;
    private static final long PDF_SINGLE_PAGE_CACHE_TTL_MILLIS = TimeUnit.MINUTES.toMillis(PDF_SINGLE_PAGE_CACHE_TTL_MINUTES);
    private static final String LEGACY_COMPLETED_WITHOUT_USAGE_MESSAGE = "历史数据未统计实际 Tokens，可按需重试以回写实际向量化结果";
    private static final String LEGACY_FAILED_MESSAGE = "历史向量化结果缺失，可点击重试向量化重新处理";
    private static final Map<String, InMemoryPdfPreviewCache> PDF_SINGLE_PAGE_LOCAL_CACHE = new ConcurrentHashMap<>();

    @Autowired
    private FileUploadRepository fileUploadRepository;

    @Autowired
    private DocumentVectorRepository documentVectorRepository;

    @Autowired
    private ChunkInfoRepository chunkInfoRepository;

    @Autowired
    private MinioClient minioClient;

    @Value("${minio.bucketName:uploads}")
    private String minioBucketName;

    @Autowired
    private ElasticsearchService elasticsearchService;

    @Autowired
    private OrgTagCacheService orgTagCacheService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UploadService uploadService;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private ParseService parseService;

    @Autowired
    private VectorizationService vectorizationService;

    @Autowired
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Autowired
    private KafkaConfig kafkaConfig;

    @Transactional
    public void deleteDocument(String fileMd5, String userId) {
        removeDocument(fileMd5, userId, true);
    }

    @Transactional
    public void cleanupBootstrapDocument(String fileMd5, String ownerId) {
        // 内置导入可能在保存上传记录前失败，允许清理该上传者已写入的部分切片。
        removeDocument(fileMd5, ownerId, false);
    }

    private void removeDocument(String fileMd5, String ownerId, boolean requireOwner) {
        List<FileUpload> references = fileUploadRepository.findByFileMd5OrderByIdAsc(fileMd5);
        if (requireOwner && references.stream().noneMatch(f -> ownerId.equals(f.getUserId()))) {
            throw new IllegalArgumentException("文件不存在");
        }

        // 上传记录、切片及 ES 权限按用户隔离，合并对象、上传分片和 PDF 缓存按内容共享。
        boolean shared = references.stream().anyMatch(f -> !ownerId.equals(f.getUserId()));
        if (shared) {
            elasticsearchService.deleteByFileMd5AndUserId(fileMd5, ownerId);
            documentVectorRepository.deleteByFileMd5AndUserId(fileMd5, ownerId);
        } else {
            elasticsearchService.deleteByFileMd5(fileMd5);
            documentVectorRepository.deleteByFileMd5(fileMd5);
            List<Integer> chunkIndexes = chunkInfoRepository.findChunkIndexesByFileMd5(fileMd5);
            chunkInfoRepository.deleteByFileMd5(fileMd5);
            for (Integer index : chunkIndexes) {
                removeObject("chunks/" + fileMd5 + "/" + index);
            }
            // 同名文件可能属于另一份内容，存储异常时不能改用文件名执行删除。
            removeObject("merged/" + fileMd5);
            invalidatePdfSinglePagePreviewCache(fileMd5);
        }
        fileUploadRepository.deleteByFileMd5AndUserId(fileMd5, ownerId);
        uploadService.deleteFileMark(fileMd5, ownerId);
    }

    private void removeObject(String objectName) {
        try {
            minioClient.removeObject(RemoveObjectArgs.builder().bucket(minioBucketName).object(objectName).build());
        } catch (Exception e) {
            throw new IllegalStateException("清理文档对象失败", e);
        }
    }

    @Transactional
    public VectorizationService.VectorizationUsageResult reindexDocument(
            String fileMd5, String ownerId, String requesterId) {
        FileUpload file = lockUpload(fileMd5, ownerId);
        return rebuildIndex(file, requesterId);
    }

    @Transactional
    public void processFileTask(FileProcessingTask task) {
        // 以当前数据库归属和权限为准。等待并发任务结束后再次检查终态，避免重复消息二次计费。
        FileUpload file = fileUploadRepository.findFirstByFileMd5AndUserIdOrderByIdDesc(
                task.getFileMd5(), task.getUserId()).orElse(null);
        if (file == null || file.getStatus() != FileUpload.STATUS_COMPLETED
                || FileUpload.VECTORIZATION_STATUS_COMPLETED.equals(file.getVectorizationStatus())) {
            return;
        }
        String requesterId = FileProcessingTask.TASK_TYPE_REINDEX.equals(task.getTaskType())
                && task.getRequesterId() != null && !task.getRequesterId().isBlank()
                ? task.getRequesterId() : file.getUserId();
        rebuildIndex(file, requesterId);
    }

    private FileUpload lockUpload(String fileMd5, String ownerId) {
        return fileUploadRepository.findFirstByFileMd5AndUserIdOrderByIdDesc(fileMd5, ownerId)
                .orElseThrow(() -> new IllegalArgumentException("文件不存在"));
    }

    private VectorizationService.VectorizationUsageResult rebuildIndex(FileUpload file, String requesterId) {
        String fileMd5 = file.getFileMd5();
        String ownerId = file.getUserId();
        // 直接从存储读取合并对象，避免积压任务依赖已过期的临时下载链接。
        try (InputStream stream = uploadService.getMergedFileStream(fileMd5)) {
            documentVectorRepository.deleteByFileMd5AndUserId(fileMd5, ownerId);
            parseService.parseAndSave(fileMd5, stream, ownerId, file.getOrgTag(), file.isPublic());
            var result = vectorizationService.vectorizeWithUsage(
                    fileMd5, ownerId, file.getOrgTag(), file.isPublic(), requesterId);
            file.setActualEmbeddingTokens((long) result.actualEmbeddingTokens());
            file.setActualChunkCount(result.actualChunkCount());
            file.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_COMPLETED);
            file.setVectorizationErrorMessage(null);
            return result;
        } catch (Exception e) {
            throw new IllegalStateException("文档索引处理失败: " + e.getMessage(), e);
        }
    }

    @Transactional
    public FileUpload enqueueAsyncVectorizationRetry(String fileMd5, String ownerId, String requesterId) {
        FileUpload fileUpload = lockUpload(fileMd5, ownerId);
        fileUpload.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_PROCESSING);
        fileUpload.setVectorizationErrorMessage(null);
        fileUpload.setActualEmbeddingTokens(null);
        fileUpload.setActualChunkCount(null);

        FileProcessingTask task = new FileProcessingTask(
                fileUpload.getFileMd5(),
                null,
                fileUpload.getFileName(),
                fileUpload.getUserId(),
                fileUpload.getOrgTag(),
                fileUpload.isPublic(),
                FileProcessingTask.TASK_TYPE_REINDEX,
                requesterId
        );

        kafkaTemplate.executeInTransaction(kt -> {
            kt.send(kafkaConfig.getFileProcessingTopic(), task);
            return true;
        });

        logger.info("已发送异步向量化重试任务: fileMd5={}, requesterId={}", fileMd5, requesterId);
        return fileUpload;
    }

    // 由控制器或消费者在重建事务回滚之后调用，避免 FAILED 状态一起回滚。
    @Transactional
    public void markVectorizationFailed(String fileMd5, String ownerId, Throwable error) {
        fileUploadRepository.findFirstByFileMd5AndUserIdOrderByIdDesc(fileMd5, ownerId).ifPresent(file -> {
            file.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_FAILED);
            file.setVectorizationErrorMessage(trimVectorizationErrorMessage(resolveVectorizationErrorMessage(error)));
        });
    }

    private String resolveVectorizationErrorMessage(Throwable error) {
        Throwable current = error;
        String deepestMessage = null;

        while (current != null) {
            String message = current.getMessage();
            if (message != null && !message.isBlank()) {
                deepestMessage = message;
                if (message.contains("余额不足")) {
                    return message;
                }
            }
            current = current.getCause();
        }

        if (deepestMessage == null || deepestMessage.isBlank()) {
            return "向量化失败，请稍后重试";
        }

        if ("向量化失败".equals(deepestMessage) || "Error processing task".equals(deepestMessage)) {
            return "向量化失败，请稍后重试";
        }

        return deepestMessage;
    }

    private String trimVectorizationErrorMessage(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) {
            return "向量化失败，请稍后重试";
        }
        return errorMessage.length() > 1000 ? errorMessage.substring(0, 1000) : errorMessage;
    }
    
    /**
     * 获取用户可访问的所有文件列表
     * 包括用户自己的文件、公开文件和用户所属组织的文件（支持层级权限）
     *
     * @param userId 用户ID
     * @param orgTags 用户所属的组织标签（逗号分隔的字符串，仅供兼容性使用）
     * @return 用户可访问的文件列表
     */
    public List<FileUpload> getAccessibleFiles(String userId, String orgTags) {
        logger.info("获取用户可访问文件列表: userId={}", userId);
        
        try {
            backfillLegacyVectorizationStatuses();

            User user = resolveUser(userId);
            String userDbId = String.valueOf(user.getId());
            
            List<String> userEffectiveTags = orgTagCacheService.getUserEffectiveOrgTags(user);
            logger.debug("用户有效组织标签: {}", userEffectiveTags);
            
            // 使用有效标签查询文件
            List<FileUpload> files;
                // 查询用户可访问的所有文件（考虑层级标签）
                files = fileUploadRepository.findAccessibleFilesWithTags(userDbId, userEffectiveTags);
                logger.debug("使用有效组织标签查询文件");

            files = deduplicateFileUploads(files);
            logger.info("成功获取用户可访问文件列表: userId={}, fileCount={}", userId, files.size());
            return files;
        } catch (Exception e) {
            logger.error("获取用户可访问文件列表失败: userId={}", userId, e);
            throw new RuntimeException("获取可访问文件列表失败: " + e.getMessage(), e);
        }
    }
    
    /**
     * 获取用户上传的所有文件列表
     *
     * @param userId 用户ID
     * @return 用户上传的文件列表
     */
    public List<FileUpload> getUserUploadedFiles(String userId) {
        logger.info("获取用户上传的文件列表: userId={}", userId);
        
        try {
            backfillLegacyVectorizationStatuses();
            List<FileUpload> files = fileUploadRepository.findByUserId(userId);
            files = deduplicateFileUploads(files);
            logger.info("成功获取用户上传的文件列表: userId={}, fileCount={}", userId, files.size());
            return files;
        } catch (Exception e) {
            logger.error("获取用户上传的文件列表失败: userId={}", userId, e);
            throw new RuntimeException("获取用户上传的文件列表失败: " + e.getMessage(), e);
        }
    }

    public Optional<FileUpload> findVisibleUpload(String fileMd5, String ownerId, String userId) {
        // 请求中的 ownerId 只定位记录，跨用户访问仍按当前数据库中的组织成员关系授权。
        return fileUploadRepository.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(fileMd5, ownerId)
                .filter(file -> file.isPublic() || ownerId.equals(userId)
                        || (userId != null && file.getOrgTag() != null
                        && orgTagCacheService.getUserEffectiveOrgTags(resolveUser(userId)).contains(file.getOrgTag())));
    }

    private User resolveUser(String userId) {
        try {
            Long userIdLong = Long.parseLong(userId);
            return userRepository.findById(userIdLong)
                    .orElseThrow(() -> new RuntimeException("用户不存在: " + userId));
        } catch (NumberFormatException ignored) {
            return userRepository.findByUsername(userId)
                    .orElseThrow(() -> new RuntimeException("用户不存在: " + userId));
        }
    }

    private List<FileUpload> deduplicateFileUploads(List<FileUpload> files) {
        if (files == null || files.size() < 2) {
            return files;
        }

        Map<String, FileUpload> deduplicated = new LinkedHashMap<>();
        int duplicateCount = 0;
        for (FileUpload file : files) {
            if (file == null) {
                continue;
            }

            String key = file.getFileMd5() + ":" + file.getUserId();
            FileUpload existing = deduplicated.get(key);
            if (existing == null) {
                deduplicated.put(key, file);
                continue;
            }

            duplicateCount++;
            deduplicated.put(key, choosePreferredFileUpload(existing, file));
        }

        if (duplicateCount > 0) {
            logger.warn("检测到重复文件记录，列表返回前已合并: duplicateCount={}, uniqueCount={}",
                    duplicateCount, deduplicated.size());
        }

        return new ArrayList<>(deduplicated.values());
    }

    private FileUpload choosePreferredFileUpload(FileUpload current, FileUpload candidate) {

        boolean currentCompleted = current.getStatus() == FileUpload.STATUS_COMPLETED;
        boolean candidateCompleted = candidate.getStatus() == FileUpload.STATUS_COMPLETED;
        if (currentCompleted != candidateCompleted) {
            return candidateCompleted ? candidate : current;
        }

        int mergedAtCompare = compareNullableDateTime(candidate.getMergedAt(), current.getMergedAt());
        if (mergedAtCompare > 0) {
            return candidate;
        }

        int createdAtCompare = compareNullableDateTime(candidate.getCreatedAt(), current.getCreatedAt());
        if (createdAtCompare > 0) {
            return candidate;
        }

        if (candidate.getId() != null && current.getId() != null && candidate.getId() > current.getId()) {
            return candidate;
        }

        return current;
    }

    private int compareNullableDateTime(java.time.LocalDateTime left, java.time.LocalDateTime right) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return -1;
        }
        if (right == null) {
            return 1;
        }
        return left.compareTo(right);
    }

    private void backfillLegacyVectorizationStatuses() {
        backfillLegacyVectorizationStatuses(fileUploadRepository.findAllByVectorizationStatusIsNull());
    }

    private void backfillLegacyVectorizationStatuses(List<FileUpload> files) {
        if (files == null || files.isEmpty()) {
            return;
        }

        for (FileUpload file : files) {
            if (file == null || file.getVectorizationStatus() != null) {
                continue;
            }

            boolean changed = false;
            if (file.getStatus() != FileUpload.STATUS_COMPLETED) {
                continue;
            }

            if (file.getActualEmbeddingTokens() != null || file.getActualChunkCount() != null) {
                file.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_COMPLETED);
                file.setVectorizationErrorMessage(null);
                changed = true;
            } else {
                long vectorCount = documentVectorRepository.countByFileMd5AndUserId(file.getFileMd5(), file.getUserId());
                if (vectorCount > 0) {
                    file.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_COMPLETED);
                    file.setVectorizationErrorMessage(LEGACY_COMPLETED_WITHOUT_USAGE_MESSAGE);
                    changed = true;
                } else if (file.getEstimatedEmbeddingTokens() != null || file.getEstimatedChunkCount() != null) {
                    file.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_FAILED);
                    file.setVectorizationErrorMessage(LEGACY_FAILED_MESSAGE);
                    changed = true;
                }
            }

            if (changed) {
                fileUploadRepository.save(file);
            }
        }
    }
    
    // 调用方已经按权限选定上传记录，禁止再按摘要切换到别人的文件名。
    public String generateDownloadUrl(FileUpload file) {
        try {
            String objectName = "merged/" + file.getFileMd5();
            try {
                // 预签名本身不校验对象是否存在，先确认路径，兼容按文件名存储的旧数据。
                minioClient.statObject(StatObjectArgs.builder().bucket(minioBucketName).object(objectName).build());
            } catch (ErrorResponseException missing) {
                objectName = legacyObjectName(file, missing);
                minioClient.statObject(StatObjectArgs.builder().bucket(minioBucketName).object(objectName).build());
            }
            String url = minioClient.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET).bucket(minioBucketName).object(objectName).expiry(3600).build());
            return uploadService.transToPublicUrl(url);
        } catch (Exception e) {
            logger.error("生成文件下载链接失败: fileMd5={}", file.getFileMd5(), e);
            return null;
        }
    }

    public String getTextPreview(FileUpload file) {
        int maxBytes = 10 * 1024;
        try (InputStream stream = openFileStream(file)) {
            // 多读一字节区分刚好达到上限与确实截断，避免整行加载超长文本。
            byte[] bytes = stream.readNBytes(maxBytes + 1);
            if (bytes.length <= maxBytes) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
            CharBuffer chars = CharBuffer.allocate(maxBytes);
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
                    .decode(ByteBuffer.wrap(bytes, 0, maxBytes), chars, false);
            return chars.flip().toString() + "\n... (内容已截断，仅显示前10KB)";
        } catch (Exception e) {
            logger.error("读取文本预览失败: fileMd5={}", file.getFileMd5(), e);
            return null;
        }
    }

    public PdfSinglePagePreview getPdfSinglePagePreview(FileUpload fileUpload, int pageNumber) {
        String fileMd5 = fileUpload.getFileMd5();
        logger.info("生成 PDF 单页预览: fileMd5={}, pageNumber={}", fileMd5, pageNumber);

        try {
            String cacheKey = buildPdfSinglePageCacheKey(fileMd5, pageNumber);
            byte[] localPreview = getLocalPdfSinglePagePreview(cacheKey);
            if (localPreview != null) {
                logger.info("命中 PDF 单页预览本地缓存: fileMd5={}, pageNumber={}, previewSize={}",
                        fileMd5, pageNumber, localPreview.length);
                return new PdfSinglePagePreview(localPreview, true);
            }

            byte[] cachedPreview = getCachedPdfSinglePagePreview(cacheKey);
            if (cachedPreview != null) {
                cacheLocalPdfSinglePagePreview(cacheKey, cachedPreview);
                logger.info("命中 PDF 单页预览缓存: fileMd5={}, pageNumber={}, previewSize={}",
                        fileMd5, pageNumber, cachedPreview.length);
                return new PdfSinglePagePreview(cachedPreview, true);
            }

            try (InputStream inputStream = openFileStream(fileUpload);
                 PDDocument sourceDocument = PDDocument.load(inputStream);
                 PDDocument singlePageDocument = new PDDocument();
                 ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {

                int totalPages = sourceDocument.getNumberOfPages();
                if (pageNumber < 1 || pageNumber > totalPages) {
                    throw new IllegalArgumentException("页码超出范围: " + pageNumber + "/" + totalPages);
                }

                singlePageDocument.importPage(sourceDocument.getPage(pageNumber - 1));
                singlePageDocument.save(outputStream);

                byte[] previewBytes = outputStream.toByteArray();
                cacheLocalPdfSinglePagePreview(cacheKey, previewBytes);
                cachePdfSinglePagePreview(cacheKey, previewBytes);
                logger.info("成功生成 PDF 单页预览: fileMd5={}, pageNumber={}, previewSize={}",
                        fileMd5, pageNumber, outputStream.size());
                return new PdfSinglePagePreview(previewBytes, false);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            logger.error("生成 PDF 单页预览失败: fileMd5={}, pageNumber={}", fileMd5, pageNumber, e);
            throw new RuntimeException("生成 PDF 单页预览失败: " + e.getMessage(), e);
        }
    }
    
    private InputStream openFileStream(FileUpload file) throws Exception {
        try {
            return minioClient.getObject(GetObjectArgs.builder().bucket(minioBucketName)
                    .object("merged/" + file.getFileMd5()).build());
        } catch (ErrorResponseException missing) {
            return minioClient.getObject(GetObjectArgs.builder().bucket(minioBucketName)
                    .object(legacyObjectName(file, missing)).build());
        }
    }

    private String legacyObjectName(FileUpload file, ErrorResponseException missing) throws ErrorResponseException {
        String name = file.getFileName();
        // 只有对象确实缺失且旧路径无歧义时才回退，连接错误或无权限不能触发跨文件读取。
        if (!"NoSuchKey".equals(missing.errorResponse().code()) || name == null || name.isBlank()
                || name.matches("[a-fA-F0-9]{32}") || fileUploadRepository.existsByFileNameAndFileMd5Not(name, file.getFileMd5())) {
            throw missing;
        }
        return "merged/" + name;
    }

    private String buildPdfSinglePageCacheKey(String fileMd5, int pageNumber) {
        return PDF_SINGLE_PAGE_CACHE_PREFIX + fileMd5 + ":" + pageNumber;
    }

    private byte[] getLocalPdfSinglePagePreview(String cacheKey) {
        InMemoryPdfPreviewCache cached = PDF_SINGLE_PAGE_LOCAL_CACHE.get(cacheKey);
        if (cached == null) {
            return null;
        }

        if (cached.expiresAtMillis() <= System.currentTimeMillis()) {
            PDF_SINGLE_PAGE_LOCAL_CACHE.remove(cacheKey);
            return null;
        }

        return cached.content();
    }

    private void cacheLocalPdfSinglePagePreview(String cacheKey, byte[] previewBytes) {
        PDF_SINGLE_PAGE_LOCAL_CACHE.put(
                cacheKey,
                new InMemoryPdfPreviewCache(previewBytes, System.currentTimeMillis() + PDF_SINGLE_PAGE_CACHE_TTL_MILLIS)
        );
    }

    private byte[] getCachedPdfSinglePagePreview(String cacheKey) {
        try {
            String normalizedValue = stringRedisTemplate.opsForValue().get(cacheKey);
            if (normalizedValue != null && !normalizedValue.isBlank()) {
                normalizedValue = normalizedValue.trim();
                if (normalizedValue.startsWith("\"") && normalizedValue.endsWith("\"") && normalizedValue.length() >= 2) {
                    normalizedValue = normalizedValue.substring(1, normalizedValue.length() - 1);
                }
                logger.info("命中 PDF 单页预览缓存 key: cacheKey={}, encodedLength={}", cacheKey, normalizedValue.length());
                return Base64.getDecoder().decode(normalizedValue);
            }
            logger.info("未命中 PDF 单页预览缓存 key: cacheKey={}", cacheKey);
        } catch (Exception e) {
            logger.warn("读取 PDF 单页预览缓存失败: cacheKey={}, error={}", cacheKey, e.getMessage());
        }
        return null;
    }

    private void cachePdfSinglePagePreview(String cacheKey, byte[] previewBytes) {
        try {
            String encodedPreview = Base64.getEncoder().encodeToString(previewBytes);
            stringRedisTemplate.opsForValue().set(
                    cacheKey,
                    encodedPreview,
                    PDF_SINGLE_PAGE_CACHE_TTL_MINUTES,
                    TimeUnit.MINUTES
            );
            String storedValue = stringRedisTemplate.opsForValue().get(cacheKey);
            Long ttlSeconds = stringRedisTemplate.getExpire(cacheKey, TimeUnit.SECONDS);
            logger.info("写入 PDF 单页预览缓存完成: cacheKey={}, encodedLength={}, storedLength={}, ttlSeconds={}",
                    cacheKey,
                    encodedPreview.length(),
                    storedValue != null ? storedValue.length() : 0,
                    ttlSeconds);
        } catch (Exception e) {
            logger.warn("写入 PDF 单页预览缓存失败: cacheKey={}, error={}", cacheKey, e.getMessage());
        }
    }

    private void invalidatePdfSinglePagePreviewCache(String fileMd5) {
        try {
            PDF_SINGLE_PAGE_LOCAL_CACHE.keySet().removeIf(key -> key.startsWith(PDF_SINGLE_PAGE_CACHE_PREFIX + fileMd5 + ":"));
            Set<String> cacheKeys = stringRedisTemplate.keys(PDF_SINGLE_PAGE_CACHE_PREFIX + fileMd5 + ":*");
            if (cacheKeys != null && !cacheKeys.isEmpty()) {
                stringRedisTemplate.delete(cacheKeys);
                logger.info("删除 PDF 单页预览缓存: fileMd5={}, cacheCount={}", fileMd5, cacheKeys.size());
            }
        } catch (Exception e) {
            logger.warn("删除 PDF 单页预览缓存失败: fileMd5={}, error={}", fileMd5, e.getMessage());
        }
    }
}
