package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.BootstrapKnowledgeInitializer;
import com.yizhaoqi.smartpai.config.KafkaConfig;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.DocumentChunkWriter;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import io.minio.MinioClient;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@DataJpaTest(showSql = false)
@Import({ParseService.class, DocumentChunkWriter.class, DocumentService.class})
@MockitoBean(types = {UsageQuotaService.class, StringRedisTemplate.class, KafkaTemplate.class, KafkaConfig.class,
        UploadService.class, OrgTagCacheService.class, MinioClient.class, VectorizationService.class})
class ParseServiceChunkWriteTest {
    private static final String MD5 = "df".repeat(16);

    @Autowired ParseService parser;
    @Autowired DocumentVectorRepository vectors;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired DocumentService documents;
    @Autowired FileUploadRepository files;
    @MockitoBean ElasticsearchService search;

    // H2 的 SET 命令会隐式提交，只能在测试事务外切换。
    @BeforeTransaction
    void enableStatistics() {
        jdbc.execute("SET QUERY_STATISTICS TRUE");
    }

    @AfterTransaction
    void disableStatistics() {
        jdbc.execute("SET QUERY_STATISTICS FALSE");
    }

    @Test
    void tikaWritesBoundedStatementsAndJpaReadsAllChunksInTheOuterTransaction() throws Exception {
        List<String> parts = IntStream.rangeClosed(1, 257)
                .mapToObj(i -> "镜架 " + i + " ' ? " + "中文内容".repeat(100))
                .toList();
        var input = new ByteArrayInputStream(String.join("\n\n", parts).getBytes(StandardCharsets.UTF_8));
        // 从 H2 统计实际执行次数，覆盖 Hibernate 与 JDBC 两条写入路径。
        long before = inserts();
        parser.parseAndSave(MD5, input, "one", "team", false);
        List<DocumentVector> rows = vectors.findByFileMd5AndUserIdOrderByChunkIdAsc(MD5, "one");
        assertThat(rows).hasSize(257);
        assertThat(rows).extracting(DocumentVector::getVectorId).isSorted().doesNotHaveDuplicates();
        for (int i = 0; i < rows.size(); i++) {
            DocumentVector row = rows.get(i);
            assertThat(row.getChunkId()).isEqualTo(i + 1);
            assertThat(row.getTextContent()).endsWith(parts.get(i));
            assertThat(row.getPageNumber()).isNull();
            assertThat(row.getModelVersion()).isNull();
            assertThat(row.getOrgTag()).isEqualTo("team");
            assertThat(row.isPublic()).isFalse();
        }
        assertThat(inserts() - before).isEqualTo(3);
    }

    @Test
    void pageNumbersAndOffsetsSurviveEmptyPagesAndBoundParameters() {
        String text = "  A' ?  \\ \n镜片😀  ";
        assertThat(savePage(List.of(text), 0, 2)).isOne();
        assertThat(savePage(List.of(), 1, 3)).isOne();
        assertThat(savePage(List.of("后页", "末行"), 1, 4)).isEqualTo(3);
        var rows = vectors.findByFileMd5AndUserIdOrderByChunkIdAsc(MD5, "one");
        assertThat(rows).extracting(DocumentVector::getChunkId).containsExactly(1, 2, 3);
        assertThat(rows).extracting(DocumentVector::getPageNumber).containsExactly(2, 4, 4);
        assertThat(rows).extracting(DocumentVector::getAnchorText).containsExactly("A' ? \\ 镜片😀", "后页", "末行");
        assertThat(rows.get(0).getTextContent()).isEqualTo(text);
        assertThat(rows).allMatch(row -> row.isPublic() && row.getOrgTag() == null);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void failedSecondStatementRollsBackOnlyTheCurrentPageWhenThereIsNoOuterTransaction() {
        // 第二页第 129 条触发约束，验证第一个已成功的 INSERT 不会单独提交。
        jdbc.execute("ALTER TABLE document_vectors ADD CONSTRAINT reject_130 CHECK (chunk_id <> 130)");
        try {
            savePage(List.of("第一页"), 0, 1);
            assertThatThrownBy(() -> savePage(Collections.nCopies(129, "第二页"), 1, 2))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(vectors.findByFileMd5AndUserIdOrderByChunkIdAsc(MD5, "one"))
                    .extracting(DocumentVector::getTextContent).containsExactly("第一页");
        } finally {
            jdbc.execute("ALTER TABLE document_vectors DROP CONSTRAINT reject_130");
            vectors.deleteByFileMd5AndUserId(MD5, "one");
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void outerRollbackRestoresPriorVersionAndRetryReplacesOnlyTheCurrentOwnersChunks() {
        try {
            savePage(List.of("旧版"), 0, 1);
            jdbc.update("INSERT INTO document_vectors(file_md5, user_id, chunk_id, is_public) VALUES (?, 'two', 1, FALSE)", MD5);
            var many = Collections.nCopies(129, "new");
            transactions.executeWithoutResult(tx -> {
                vectors.deleteByFileMd5AndUserId(MD5, "one");
                savePage(many, 0, 1);
                assertThat(vectors.countByFileMd5AndUserId(MD5, "one")).isEqualTo(129);
                tx.setRollbackOnly();
            });
            assertThat(vectors.findByFileMd5AndUserIdOrderByChunkIdAsc(MD5, "one"))
                    .extracting(DocumentVector::getTextContent).containsExactly("旧版");
            transactions.executeWithoutResult(tx -> {
                vectors.deleteByFileMd5AndUserId(MD5, "one");
                savePage(many, 0, 1);
            });
            assertThat(vectors.countByFileMd5AndUserId(MD5, "one")).isEqualTo(129);
            assertThat(vectors.countByFileMd5AndUserId(MD5, "two")).isOne();
        } finally {
            vectors.deleteByFileMd5AndUserId(MD5, "one");
            vectors.deleteByFileMd5AndUserId(MD5, "two");
        }
    }

    @Test
    void oversizeTextIsWrittenAloneWithoutSplittingOrTruncation() {
        var chunks = List.of("开头", "短句", "大段内容".repeat(40_000), "末尾");
        long before = inserts();
        assertThat(savePage(chunks, 0, 1)).isEqualTo(4);
        assertThat(inserts() - before).isEqualTo(3);
        assertThat(vectors.findByFileMd5AndUserIdOrderByChunkIdAsc(MD5, "one"))
                .extracting(DocumentVector::getTextContent).containsExactlyElementsOf(chunks);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void bootstrapCleansCommittedParentsAndRetriesWithoutTouchingAnotherOwner(@TempDir Path directory) throws Exception {
        String input = String.join("\n\n", IntStream.rangeClosed(1, 140)
                .mapToObj(i -> "记录" + i + " 镜架 SKU#A" + i + "  度数 +2.25，\n门店复核。" +
                        "订货请注明型号、折射率、镜片颜色和库存。".repeat(22)).toList());
        Path path = Files.writeString(directory.resolve("bootstrap.txt"), input);
        String digest = DigestUtils.md5Hex(input);
        var loader = new BootstrapKnowledgeInitializer(documents, parser, mock(VectorizationService.class),
                search, files, vectors, mock(MinioClient.class), mock(UserRepository.class));
        ReflectionTestUtils.setField(loader, "bootstrapDocumentPath", path.toString());
        ReflectionTestUtils.setField(loader, "bootstrapOrgTag", "team");
        ReflectionTestUtils.setField(loader, "bootstrapUserId", "one");
        ReflectionTestUtils.setField(loader, "minioBucketName", "test-bucket");

        // 启动清理先删除索引，再删除同一上传者的切片，此时可看到已提交的完整父块。
        List<Long> beforeCleanup = new ArrayList<>();
        doAnswer(call -> beforeCleanup.add(vectors.countByFileMd5AndUserId(digest, "one")))
                .when(search).deleteByFileMd5AndUserId(digest, "one");
        Object originalSize = ReflectionTestUtils.getField(parser, "parentChunkSize");
        try {
            ReflectionTestUtils.setField(parser, "parentChunkSize", 4096);
            FileUpload other = new FileUpload();
            other.setUserId("two");
            other.setFileName("other.txt");
            other.setFileMd5(digest);
            files.save(other);
            jdbc.update("INSERT INTO document_vectors(file_md5, user_id, chunk_id, is_public) VALUES (?, 'two', 1, FALSE)", digest);
            jdbc.execute("ALTER TABLE document_vectors ADD CONSTRAINT reject_133 CHECK (chunk_id <> 133)");
            try {
                assertThatThrownBy(() -> loader.run()).hasRootCauseInstanceOf(SQLException.class);
            } finally {
                jdbc.execute("ALTER TABLE document_vectors DROP CONSTRAINT reject_133");
            }
            assertThat(beforeCleanup).hasSize(2);
            assertThat(beforeCleanup.get(1)).isBetween(1L, 131L);
            assertThat(vectors.countByFileMd5AndUserId(digest, "one")).isZero();
            assertThat(vectors.countByFileMd5AndUserId(digest, "two")).isOne();

            loader.run();
            var rows = vectors.findByFileMd5AndUserIdOrderByChunkIdAsc(digest, "one");
            assertThat(rows.size()).isGreaterThan(133);
            assertThat(rows).extracting(DocumentVector::getChunkId)
                    .containsExactlyElementsOf(IntStream.rangeClosed(1, rows.size()).boxed().toList());
            assertThat(vectors.countByFileMd5AndUserId(digest, "two")).isOne();
        } finally {
            ReflectionTestUtils.setField(parser, "parentChunkSize", originalSize);
            for (String owner : List.of("one", "two")) {
                files.deleteByFileMd5AndUserId(digest, owner);
                vectors.deleteByFileMd5AndUserId(digest, owner);
            }
        }
    }

    private int savePage(List<String> chunks, int offset, int page) {
        return ReflectionTestUtils.invokeMethod(parser, "saveChildChunks", MD5, chunks, "one", null, true, offset, page);
    }

    private long inserts() {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(execution_count), 0) FROM information_schema.query_statistics
                WHERE LOWER(sql_statement) LIKE 'insert into document_vectors%'
                """, Long.class);
    }
}
