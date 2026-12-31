package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.FileUpload;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterEach;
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
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DocumentPdfPreviewCacheTest {
    private static final String MD5 = "abc12345".repeat(4);
    private static final String KEY = "preview:pdf:single-page:" + MD5 + ":1";

    @Mock MinioClient minio;
    @Mock StringRedisTemplate redis;
    @Mock ValueOperations<String, String> values;
    @InjectMocks DocumentService documents;

    @AfterEach
    void removeLocalPreview() {
        // 本地预览缓存跨实例共享，只清理当前测试写入的页。
        ((Map<?, ?>) ReflectionTestUtils.getField(DocumentService.class, "PDF_SINGLE_PAGE_LOCAL_CACHE")).remove(KEY);
    }

    @Test
    void coldPreviewWritesOnceWithoutReadingBackAndNextRequestHitsLocalCache() throws Exception {
        FileUpload file = new FileUpload();
        file.setFileMd5(MD5);
        ReflectionTestUtils.setField(documents, "minioBucketName", "uploads");
        when(redis.opsForValue()).thenReturn(values);
        try (PDDocument source = new PDDocument()) {
            source.addPage(new PDPage());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            source.save(bytes);
            when(minio.getObject(any(GetObjectArgs.class))).thenReturn(
                    new GetObjectResponse(null, null, null, null, new ByteArrayInputStream(bytes.toByteArray())));
        }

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
