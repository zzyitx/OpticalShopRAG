-- 兼容同一文件和用户下重复的分块序号，保留全部历史向量记录。
ALTER TABLE `document_vectors`
    ADD INDEX `idx_document_vectors_file_user_chunk` (`file_md5`, `user_id`, `chunk_id`)
        COMMENT '按文件和用户统计向量记录，按分块序号顺序读取原文';
