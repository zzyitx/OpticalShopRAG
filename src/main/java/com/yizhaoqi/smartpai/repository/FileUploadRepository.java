package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.FileUpload;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface FileUploadRepository extends JpaRepository<FileUpload, Long> {
    Optional<FileUpload> findFirstByFileMd5OrderByCreatedAtDesc(String fileMd5);

    // 按固定顺序锁住该内容的所有引用，防止并发删除各自误判还有其他上传人。
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<FileUpload> findByFileMd5OrderByIdAsc(String fileMd5);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<FileUpload> findFirstByFileMd5AndUserIdOrderByIdDesc(String fileMd5, String userId);

    boolean existsByOrgTag(String orgTag);

    boolean existsByFileNameAndFileMd5Not(String fileName, String fileMd5);

    List<FileUpload> findAllByVectorizationStatusIsNull();

    Optional<FileUpload> findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(String fileMd5, String userId);

    Optional<FileUpload> findFirstByFileMd5AndIsPublicTrueOrderByCreatedAtDesc(String fileMd5);

    Optional<FileUpload> findFirstByFileNameAndIsPublicTrueOrderByCreatedAtDesc(String fileName);

    Optional<FileUpload> findFirstByOrderByMergedAtDesc();

    long countByFileMd5AndUserId(String fileMd5, String userId);

    @Transactional
    @Modifying
    @Query("delete from FileUpload f where f.fileMd5 = :fileMd5 and f.userId = :userId")
    int deleteByFileMd5AndUserId(@Param("fileMd5") String fileMd5, @Param("userId") String userId);
    
    /**
     * 查询用户自己的文件和公开文件
     */
    List<FileUpload> findByUserIdOrIsPublicTrue(String userId);
    
    /**
     * 查询用户可访问的所有文件（考虑层级标签权限）
     * 包括：1. 用户自己上传的文件
     *      2. 公开的文件
     *      3. 用户所属组织的文件（包含层级关系）
     *
     * @param userId 用户ID
     * @param orgTagList 用户有效的组织标签列表（包含层级结构）
     * @return 用户可访问的文件列表
     */
    @Query("SELECT f FROM FileUpload f WHERE f.userId = :userId OR f.isPublic = true OR (f.orgTag IN :orgTagList AND f.isPublic = false)")
    List<FileUpload> findAccessibleFilesWithTags(@Param("userId") String userId, @Param("orgTagList") List<String> orgTagList);

    List<FileUpload> findByUserId(String userId);

    List<FileUpload> findByUserIdAndFileNameOrderByCreatedAtDesc(String userId, String fileName);

    List<FileUpload> findByFileMd5In(List<String> md5List);

    // Kafka 提交结果不确定时，避免覆盖消费者已写入的成功终态。
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update FileUpload f set f.vectorizationStatus = 'FAILED', f.vectorizationErrorMessage = :message " +
            "where f.id = :id and f.vectorizationStatus = 'PROCESSING'")
    int failPendingDispatch(@Param("id") Long id, @Param("message") String message);

    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE FileUpload f SET f.status = :newStatus WHERE f.id = :id AND f.status = :currentStatus")
    int updateStatusIfCurrent(@Param("id") Long id,
                              @Param("currentStatus") int currentStatus,
                              @Param("newStatus") int newStatus);
}
