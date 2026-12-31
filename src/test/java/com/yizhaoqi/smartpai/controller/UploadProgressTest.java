package com.yizhaoqi.smartpai.controller;

import com.yizhaoqi.smartpai.model.ChunkInfo;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.ChunkInfoRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.UploadService;
import com.yizhaoqi.smartpai.service.UserService;
import io.minio.MinioClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UploadProgressTest {
    @Mock FileUploadRepository files;
    @Mock ChunkInfoRepository chunks;
    @Mock RedisTemplate<String, Object> redis;
    @Mock ValueOperations<String, Object> values;
    @Mock MinioClient minio;
    @Mock UserService users;
    @Mock KafkaTemplate<String, Object> kafka;
    @InjectMocks UploadService uploads;

    private UploadController controller;
    private final FileUpload file = new FileUpload();

    @BeforeEach
    void setUp() {
        file.setId(7L);
        file.setFileName("test.pdf");
        file.setUserId("1");
        file.setTotalSize(5L * 1024 * 1024 + 1);
        file.setStatus(FileUpload.STATUS_UPLOADING);
        when(files.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1")).thenReturn(Optional.of(file));
        controller = new UploadController(uploads, kafka);
        ReflectionTestUtils.setField(controller, "fileUploadRepository", files);
        ReflectionTestUtils.setField(controller, "userService", users);
    }

    @Test
    void newChunkUsesServerTotalOnceAfterWriting() throws Exception {
        when(users.isAdminUser("1")).thenReturn(true);
        when(redis.opsForValue()).thenReturn(values);
        bitmap(new byte[]{0x40});
        var part = new MockMultipartFile("file", "test.pdf", "application/pdf", new byte[]{1});

        var response = controller.uploadChunk("md5", 1, file.getTotalSize(), "test.pdf", 99, "TEAM_A", false, part, "1");

        assertEquals(200, response.getStatusCode().value());
        assertEquals(Map.of("uploaded", List.of(1), "progress", 50.0), response.getBody().get("data"));
        var order = inOrder(chunks, values, files);
        order.verify(chunks).save(any(ChunkInfo.class));
        order.verify(values).setBit("upload:1:md5", 1, true);
        order.verify(files).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
        // 上传前检查一次，写完后读取一次进度。
        verify(files, times(2)).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
    }

    @Test
    void statusReadsFileNameAndOneProgressSnapshot() {
        bitmap(new byte[]{(byte) 0xA0}); // 第三位超出服务端分片总数。

        var response = controller.getUploadStatus("md5", "1");

        assertEquals(200, response.getStatusCode().value());
        assertEquals(Map.of("uploaded", List.of(0), "progress", 50.0, "fileName", "test.pdf", "fileType", "PDF文档"),
                response.getBody().get("data"));
        verifyNoInteractions(chunks);
        verify(files, times(2)).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
    }

    @Test
    void statusStillReturnsProgressWhenNameLookupFails() {
        when(files.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1"))
                .thenThrow(new IllegalStateException("offline")).thenReturn(Optional.of(file));
        bitmap(new byte[]{(byte) 0x80});

        var response = controller.getUploadStatus("md5", "1");

        assertEquals(200, response.getStatusCode().value());
        assertEquals(Map.of("uploaded", List.of(0), "progress", 50.0, "fileName", "unknown", "fileType", "unknown"),
                response.getBody().get("data"));
        verify(files, times(2)).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
    }

    @Test
    void mergeRechecksTotalBeforeTakingTheMergeLock() {
        // 读取位图时文件总数从两片变为三片，合并前需要复查，不能沿用展示进度。
        when(redis.execute(ArgumentMatchers.<RedisCallback<byte[]>>any())).thenAnswer(call -> {
            file.setTotalSize(11L * 1024 * 1024);
            return new byte[]{(byte) 0xC0};
        });

        var response = controller.mergeFile(new UploadController.MergeRequest("md5", "test.pdf"), "1");

        assertEquals(400, response.getStatusCode().value());
        assertEquals("文件分片未全部上传，无法合并", response.getBody().get("message"));
        verify(files, never()).updateStatusIfCurrent(anyLong(), anyInt(), anyInt());
        verifyNoInteractions(minio, kafka);
        verify(files, times(3)).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
    }

    @Test
    void legacyChunkListReadsFreshProgressOnEachCall() {
        bitmap(new byte[]{(byte) 0xC0});
        assertEquals(List.of(0, 1), uploads.getUploadedChunks("md5", "1"));

        file.setTotalSize(1);
        assertEquals(List.of(0), uploads.getUploadedChunks("md5", "1"));
        verify(files, times(2)).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
    }

    @Test
    void statusKeepsProgressReadErrorSeparateFromMissingBitmap() {
        when(redis.execute(ArgumentMatchers.<RedisCallback<byte[]>>any())).thenThrow(new IllegalStateException("offline"));

        var response = controller.getUploadStatus("md5", "1");

        assertEquals(500, response.getStatusCode().value());
        assertEquals("获取上传状态失败: Failed to get uploaded chunks", response.getBody().get("message"));
        verifyNoInteractions(chunks);
    }

    @Test
    void zeroSizeSkipsBitmapAndChunkLookup() {
        file.setTotalSize(0);
        var response = controller.getUploadStatus("md5", "1");
        assertEquals(Map.of("uploaded", List.of(), "progress", 0.0, "fileName", "test.pdf", "fileType", "PDF文档"),
                response.getBody().get("data"));
        verifyNoInteractions(redis, chunks);
        verify(files, times(2)).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
    }

    @ParameterizedTest
    @MethodSource("emptyBitmaps")
    void statusBackfillsMissingOrEmptyBitmap(byte[] bitmap) {
        bitmap(bitmap);
        when(redis.opsForValue()).thenReturn(values);
        when(chunks.findChunkIndexesByFileMd5("md5")).thenReturn(List.of(1));

        var response = controller.getUploadStatus("md5", "1");

        assertEquals(Map.of("uploaded", List.of(1), "progress", 50.0, "fileName", "test.pdf", "fileType", "PDF文档"),
                response.getBody().get("data"));
        verify(values).setBit("upload:1:md5", 1, true);
        verify(files, times(2)).findFirstByFileMd5AndUserIdOrderByCreatedAtDesc("md5", "1");
    }

    private static Stream<byte[]> emptyBitmaps() {
        return Stream.of(null, new byte[0], new byte[]{0}, new byte[]{0x20});
    }

    private void bitmap(byte[] data) {
        when(redis.execute(ArgumentMatchers.<RedisCallback<byte[]>>any())).thenReturn(data);
    }
}
