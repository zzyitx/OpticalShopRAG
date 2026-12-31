-- 单条 InnoDB 更新确保失败时不保留部分回填。只按当前上传行判断，保留并发写入的状态。
-- V3 联合索引按文件和上传人定位切片。实际用量包括零，优先于切片和估算。
UPDATE file_upload AS f
LEFT JOIN document_vectors AS v
       ON v.file_md5 = f.file_md5 AND v.user_id = f.user_id
      AND f.actual_embedding_tokens IS NULL AND f.actual_chunk_count IS NULL
SET f.vectorization_status = CASE
        WHEN f.actual_embedding_tokens IS NOT NULL OR f.actual_chunk_count IS NOT NULL
             OR v.vector_id IS NOT NULL THEN 'COMPLETED'
        ELSE 'FAILED'
    END,
    f.vectorization_error_message = CASE
        WHEN f.actual_embedding_tokens IS NOT NULL OR f.actual_chunk_count IS NOT NULL THEN NULL
        WHEN v.vector_id IS NOT NULL THEN '历史数据未统计实际 Tokens，可按需重试以回写实际向量化结果'
        ELSE '历史向量化结果缺失，可点击重试向量化重新处理'
    END
WHERE f.status = 1 AND f.vectorization_status IS NULL
  AND (f.actual_embedding_tokens IS NOT NULL OR f.actual_chunk_count IS NOT NULL
       OR v.vector_id IS NOT NULL
       OR f.estimated_embedding_tokens IS NOT NULL OR f.estimated_chunk_count IS NOT NULL);
