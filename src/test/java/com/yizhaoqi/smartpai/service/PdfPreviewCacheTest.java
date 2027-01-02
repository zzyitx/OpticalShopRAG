package com.yizhaoqi.smartpai.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class PdfPreviewCacheTest {
    private final AtomicLong now = new AtomicLong();

    @Test
    void zeroBytesOrZeroEntriesDisablesLocalCaching() {
        var noBytes = new PdfPreviewCache(0, 1, now::get);
        var noEntries = new PdfPreviewCache(5, 0, now::get);
        noBytes.put("a", new byte[1]);
        noEntries.put("a", new byte[1]);
        assertThat(noBytes.get("a")).isNull();
        assertThat(noEntries.get("a")).isNull();
    }

    @Test
    void smallPagesRespectTheEntryLimitAndReadsProtectHotPages() {
        var cache = new PdfPreviewCache(100, 2, now::get);
        cache.put("a", new byte[1]);
        cache.put("b", new byte[1]);
        assertThat(cache.get("a")).isNotNull();
        cache.put("c", new byte[1]);
        assertThat(cache.get("b")).isNull();
        assertThat(cache.get("a")).isNotNull();
        assertThat(cache.get("c")).isNotNull();
    }

    @Test
    void oversizedPagesLeaveTheWorkingSetIntactAndLargePagesEvictEnoughBytes() {
        var cache = new PdfPreviewCache(6, 10, now::get);
        cache.put("a", new byte[2]);
        cache.put("b", new byte[2]);
        cache.put("c", new byte[2]);
        cache.put("oversized", new byte[7]);
        assertThat(cache.get("oversized")).isNull();
        assertThat(cache.get("a")).isNotNull();
        assertThat(cache.get("b")).isNotNull();
        assertThat(cache.get("c")).isNotNull();
        cache.put("d", new byte[4]);
        assertThat(cache.get("a")).isNull();
        assertThat(cache.get("b")).isNull();
        assertThat(cache.get("c")).isNotNull();
        assertThat(cache.get("d")).hasSize(4);
    }

    @Test
    void replacingAKeyResetsItsWriteTimeAndReleasesItsOldBytes() {
        var cache = new PdfPreviewCache(5, 10, now::get);
        cache.put("a", new byte[5]);
        now.set(TimeUnit.MINUTES.toNanos(1));
        cache.put("a", new byte[2]);
        cache.put("b", new byte[3]);
        now.set(TimeUnit.MINUTES.toNanos(30));
        assertThat(cache.get("a")).hasSize(2);
        assertThat(cache.get("b")).hasSize(3);
        now.set(TimeUnit.MINUTES.toNanos(31));
        assertThat(cache.get("a")).isNull();
    }

    @Test
    void unrelatedReadReclaimsExpiredPagesEvenAfterARecentHit() {
        var cache = new PdfPreviewCache(5, 10, now::get);
        cache.put("a", new byte[2]);
        now.set(TimeUnit.MINUTES.toNanos(29));
        cache.put("b", new byte[3]);
        assertThat(cache.get("a")).isNotNull();
        now.set(TimeUnit.MINUTES.toNanos(30));
        assertThat(cache.get("unrelated")).isNull();
        // 先观察仍驻留的内容，再访问旧键，避免按键清理掩盖问题。
        assertThat(ReflectionTestUtils.getField(cache, "bytes")).isEqualTo(3L);
        assertThat(cache.get("a")).isNull();
        assertThat(cache.get("b")).hasSize(3);
        now.set(TimeUnit.MINUTES.toNanos(59));
        cache.put("c", new byte[1]);
        assertThat(ReflectionTestUtils.getField(cache, "bytes")).isEqualTo(1L);
    }

    @Test
    void invalidationOnlyRemovesTheSelectedFileAndFreesItsBudget() {
        var cache = new PdfPreviewCache(5, 10, now::get);
        cache.put("a:1", new byte[1]);
        cache.put("a:2", new byte[2]);
        cache.put("aa:1", new byte[2]);
        cache.invalidate("a:");
        cache.put("b:1", new byte[3]);
        assertThat(cache.get("a:1")).isNull();
        assertThat(cache.get("a:2")).isNull();
        assertThat(cache.get("aa:1")).hasSize(2);
        assertThat(cache.get("b:1")).hasSize(3);
    }

    @Test
    void concurrentReplacementEvictionAndDeletionKeepTheByteCountConsistent() throws Exception {
        var cache = new PdfPreviewCache(100, 8, now::get);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(4);
        var tasks = new ArrayList<Future<?>>();
        try {
            for (int worker = 0; worker < 4; worker++) {
                int offset = worker;
                tasks.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 500; i++) {
                        String key = (i + offset) % 3 + ":" + i % 5;
                        cache.put(key, new byte[1 + (i + offset) % 30]);
                        cache.get(key);
                        if (i % 17 == 0) {
                            cache.invalidate("1:");
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var task : tasks) {
                task.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        var pages = (Map<?, ?>) ReflectionTestUtils.getField(cache, "pages");
        var writes = (Map<?, ?>) ReflectionTestUtils.getField(cache, "writtenAt");
        assertThat(pages).hasSizeLessThanOrEqualTo(8);
        assertThat(writes.keySet()).isEqualTo(pages.keySet());
        long bytes = pages.values().stream().mapToLong(value -> ((byte[]) value).length).sum();
        assertThat(bytes).isLessThanOrEqualTo(100);
        assertThat(ReflectionTestUtils.getField(cache, "bytes")).isEqualTo(bytes);
    }
}
