package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.FileUpload;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DocumentPdfPreviewCacheTest {
    private static final String MD5 = "abc12345".repeat(4);
    private static final String PREFIX = "preview:pdf:single-page:" + MD5 + ":";
    private static final String KEY = PREFIX + "1";
    private final FileUpload file = new FileUpload();

    @Mock MinioClient minio;
    @Mock StringRedisTemplate redis;
    @Mock ValueOperations<String, String> values;
    @InjectMocks DocumentService documents = new DocumentService(4096, 16);

    @BeforeEach
    void setUp() {
        file.setFileMd5(MD5);
        ReflectionTestUtils.setField(documents, "minioBucketName", "uploads");
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void redisReadOverlappingDeletionCannotRefillTheDeletedPage() {
        when(values.get(KEY)).thenAnswer(invocation -> {
            // Redis 已返回旧值，模拟内容尚未回填时，最后一位所有者完成删除。
            ReflectionTestUtils.invokeMethod(documents, "invalidatePdfSinglePagePreviewCache", MD5);
            return "AQID";
        }).thenReturn("BAUG");

        assertThat(documents.getPdfSinglePagePreview(file, 1).content()).containsExactly(1, 2, 3);
        assertThat(documents.getPdfSinglePagePreview(file, 1).content()).containsExactly(4, 5, 6);
        assertThat(documents.getPdfSinglePagePreview(file, 1).content()).containsExactly(4, 5, 6);
        verify(values, times(2)).get(KEY);
        verifyNoInteractions(minio);
    }

    @Test
    void sourceReadOverlappingDeletionDoesNotWriteEitherCache() throws Exception {
        when(minio.getObject(any(GetObjectArgs.class))).thenAnswer(invocation -> {
            ReflectionTestUtils.invokeMethod(documents, "invalidatePdfSinglePagePreviewCache", MD5);
            return onePagePdf();
        });
        when(values.get(KEY)).thenReturn(null, "BAUG");

        assertThat(documents.getPdfSinglePagePreview(file, 1).cacheHit()).isFalse();
        assertThat(documents.getPdfSinglePagePreview(file, 1).content()).containsExactly(4, 5, 6);
        verify(values, times(2)).get(KEY);
        verifyNoMoreInteractions(values);
    }

    @Test
    void deletingAnotherFileDoesNotPreventLocalBackfill() {
        when(values.get(KEY)).thenAnswer(invocation -> {
            ReflectionTestUtils.invokeMethod(documents, "invalidatePdfSinglePagePreviewCache", "b".repeat(32));
            return "AQID";
        });
        documents.getPdfSinglePagePreview(file, 1);
        assertThat(documents.getPdfSinglePagePreview(file, 1).content()).containsExactly(1, 2, 3);
        verify(values).get(KEY);
    }

    @Test
    void redisBackfillEvictsTheOldestColdPageWhenLocalByteBudgetIsFull() {
        when(values.get(anyString())).thenReturn(Base64.getEncoder().encodeToString(new byte[1024]));

        for (int page = 1; page <= 5; page++) {
            assertThat(documents.getPdfSinglePagePreview(file, page).cacheHit()).isTrue();
        }
        documents.getPdfSinglePagePreview(file, 5);
        documents.getPdfSinglePagePreview(file, 1);

        verify(values, times(2)).get(KEY);
        verify(values).get(PREFIX + "5");
        verifyNoInteractions(minio);
    }

    @Test
    void oversizedRedisHitStillReturnsContentWithoutDisplacingSmallerPages() {
        when(values.get(KEY)).thenReturn("\"AQID\"");
        when(values.get(PREFIX + "2")).thenReturn(Base64.getEncoder().encodeToString(new byte[4097]));
        for (int i = 0; i < 2; i++) {
            assertThat(documents.getPdfSinglePagePreview(file, 1).content()).containsExactly(1, 2, 3);
            var large = documents.getPdfSinglePagePreview(file, 2);
            assertThat(large.cacheHit()).isTrue();
            assertThat(large.content()).hasSize(4097);
        }
        verify(values).get(KEY);
        verify(values, times(2)).get(PREFIX + "2");
        verifyNoInteractions(minio);
    }

    @Test
    void redisUnavailableAndFailedSourceReadAllowRetryThenLocalHits() throws Exception {
        when(values.get(KEY)).thenThrow(new IllegalStateException("Redis unavailable"));
        doThrow(new IllegalStateException("Redis unavailable")).when(values)
                .set(eq(KEY), anyString(), eq(30L), eq(TimeUnit.MINUTES));
        when(minio.getObject(any(GetObjectArgs.class))).thenThrow(new IOException("source unavailable"))
                .thenReturn(onePagePdf());

        assertThatThrownBy(() -> documents.getPdfSinglePagePreview(file, 1)).hasCauseInstanceOf(IOException.class);
        var retry = documents.getPdfSinglePagePreview(file, 1);
        assertThat(retry.cacheHit()).isFalse();
        assertThat(documents.getPdfSinglePagePreview(file, 1).cacheHit()).isTrue();
        verify(values, times(2)).get(KEY);
        verify(minio, times(2)).getObject(any(GetObjectArgs.class));
    }

    private GetObjectResponse onePagePdf() throws IOException {
        try (PDDocument source = new PDDocument()) {
            source.addPage(new PDPage());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            source.save(bytes);
            return new GetObjectResponse(null, null, null, null, new ByteArrayInputStream(bytes.toByteArray()));
        }
    }

    @Test
    void coldPreviewWritesOnceWithoutReadingBackAndNextRequestHitsLocalCache() throws Exception {
        when(minio.getObject(any(GetObjectArgs.class))).thenReturn(onePagePdf());

        var cold = documents.getPdfSinglePagePreview(file, 1);
        var hot = documents.getPdfSinglePagePreview(file, 1);

        assertThat(cold.cacheHit()).isFalse();
        assertThat(hot.cacheHit()).isTrue();
        assertThat(hot.content()).isEqualTo(cold.content());
        verify(values).get(KEY);
        verify(values).set(KEY, Base64.getEncoder().encodeToString(cold.content()), 30L, TimeUnit.MINUTES);
        verify(redis, never()).getExpire(anyString(), any(TimeUnit.class));
        verify(minio).getObject(any(GetObjectArgs.class));
        verifyNoMoreInteractions(values);
    }
}
