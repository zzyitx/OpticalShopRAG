package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.DocumentVector;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface DocumentVectorRepository extends JpaRepository<DocumentVector, Long> {

    List<DocumentVector> findByFileMd5AndUserIdOrderByChunkIdAsc(String fileMd5, String userId);

    long countByFileMd5AndUserId(String fileMd5, String userId);

    long countByFileMd5AndUserIdAndPageNumberIsNotNull(String fileMd5, String userId);

    @Transactional
    @Modifying
    @Query("delete from DocumentVector v where v.fileMd5 = ?1 and v.userId = ?2")
    void deleteByFileMd5AndUserId(String fileMd5, String userId);
    
    @Transactional
    @Modifying
    @Query(value = "DELETE FROM document_vectors WHERE file_md5 = ?1", nativeQuery = true)
    void deleteByFileMd5(String fileMd5);
}
