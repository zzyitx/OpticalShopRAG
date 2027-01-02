package com.yizhaoqi.smartpai.service;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 单页内容按总字节和页数双重限额淘汰。锁只保护本地索引，不涉及解析和外部存储。 */
final class PdfPreviewCache {
    static final long TTL_MINUTES = 30;
    private static final long TTL_NANOS = TimeUnit.MINUTES.toNanos(TTL_MINUTES);

    private final long maxBytes;
    private final int maxEntries;
    private final LongSupplier nanoTime;
    // 命中只更新访问顺序，写入顺序独立保留，过期清理遇到首个有效页即可停止。
    private final LinkedHashMap<String, byte[]> pages = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<String, Long> writtenAt = new LinkedHashMap<>();
    // 只在回源期间跟踪请求，不为已删除的文件永久保留版本号。
    private final Set<Load> loading = new HashSet<>();
    private long bytes;

    PdfPreviewCache(long maxBytes, int maxEntries, LongSupplier nanoTime) {
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
        this.nanoTime = nanoTime;
    }

    synchronized byte[] get(String key) {
        expire(nanoTime.getAsLong());
        return pages.get(key);
    }

    synchronized Load beginLoad(String key) {
        Load load = new Load(key);
        loading.add(load);
        return load;
    }

    final class Load implements AutoCloseable {
        private final String key;

        private Load(String key) {
            this.key = key;
        }

        // 同一页可有多个在途请求。已跨过删除的旧请求仍能响应，但不能把旧内容重新放回缓存。
        boolean putIfCurrent(byte[] content) {
            synchronized (PdfPreviewCache.this) {
                if (!loading.contains(this)) {
                    return false;
                }
                put(key, content);
                return true;
            }
        }

        @Override
        public void close() {
            synchronized (PdfPreviewCache.this) {
                loading.remove(this);
            }
        }
    }

    synchronized void put(String key, byte[] content) {
        long now = nanoTime.getAsLong();
        expire(now);
        // 超大页仍可正常返回并使用 Redis，不挤掉其他本地热页。任一上限为零即可关闭本地缓存。
        if (maxEntries <= 0 || maxBytes <= 0 || content.length > maxBytes) {
            return;
        }
        remove(key);
        while (pages.size() >= maxEntries || bytes + content.length > maxBytes) {
            remove(pages.keySet().iterator().next());
        }
        pages.put(key, content);
        writtenAt.put(key, now);
        bytes += content.length;
    }

    synchronized void invalidate(String filePrefix) {
        loading.removeIf(load -> load.key.startsWith(filePrefix));
        // 只在最后一位所有者删除文件时按前缀查找，避免遍历过程中修改同一个索引。
        for (String key : pages.keySet().toArray(String[]::new)) {
            if (key.startsWith(filePrefix)) {
                remove(key);
            }
        }
    }

    private void expire(long now) {
        while (!writtenAt.isEmpty()) {
            var oldest = writtenAt.entrySet().iterator().next();
            if (now - oldest.getValue() < TTL_NANOS) {
                break;
            }
            remove(oldest.getKey());
        }
    }

    private void remove(String key) {
        byte[] removed = pages.remove(key);
        if (removed != null) {
            writtenAt.remove(key);
            bytes -= removed.length;
        }
    }
}
