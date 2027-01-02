package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.DocumentVector;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.util.Collections;
import java.util.List;

@Repository
@RequiredArgsConstructor
public class DocumentChunkWriter {
    // 每句至多 1,152 个参数。另按正文长度分批，避免大切片拼成超大的 SQL 数据包。
    private static final int MAX_ROWS = 128;
    private static final int MAX_TEXT_CHARS = 128 * 1024;
    private static final String INSERT = """
            INSERT INTO document_vectors
                (file_md5, chunk_id, text_content, page_number, anchor_text, model_version, user_id, org_tag, is_public)
            VALUES """;

    private final JdbcTemplate jdbc;

    /**
     * 加入文档重建事务，供后续向量化在同一事务内读取。
     * 无外层事务时，每个父块或 PDF 页整体提交，任一批失败会回滚当前块的全部写入。
     */
    @Transactional
    public void insert(List<DocumentVector> rows) {
        int start = 0;
        long textChars = 0;
        for (int i = 0; i < rows.size(); i++) {
            String text = rows.get(i).getTextContent();
            int length = text == null ? 0 : text.length();
            // 单个超限切片独立写入，不能截断原文或改变原有分片编号。
            if (i > start && (i - start == MAX_ROWS || textChars + length > MAX_TEXT_CHARS)) {
                insertBatch(rows.subList(start, i));
                start = i;
                textChars = 0;
            }
            textChars += length;
        }
        if (start < rows.size()) {
            insertBatch(rows.subList(start, rows.size()));
        }
    }

    private void insertBatch(List<DocumentVector> rows) {
        // 按分片顺序绑定；vector_id 由数据库生成，后续以 chunk_id 读取，无需逐条取回主键。
        String sql = INSERT + String.join(",", Collections.nCopies(rows.size(), "(?,?,?,?,?,?,?,?,?)"));
        int inserted = jdbc.update(sql, statement -> {
            int index = 1;
            for (DocumentVector row : rows) {
                statement.setString(index++, row.getFileMd5());
                statement.setInt(index++, row.getChunkId());
                statement.setString(index++, row.getTextContent());
                statement.setObject(index++, row.getPageNumber(), Types.INTEGER);
                statement.setString(index++, row.getAnchorText());
                statement.setString(index++, row.getModelVersion());
                statement.setString(index++, row.getUserId());
                statement.setString(index++, row.getOrgTag());
                statement.setBoolean(index++, row.isPublic());
            }
        });
        if (inserted != rows.size()) {
            throw new IllegalStateException("文档切片写入数量不匹配");
        }
    }
}
