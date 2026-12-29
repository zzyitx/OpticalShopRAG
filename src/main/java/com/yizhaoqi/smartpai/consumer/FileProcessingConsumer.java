package com.yizhaoqi.smartpai.consumer;

import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.service.DocumentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

@Service
@Slf4j
@RequiredArgsConstructor
public class FileProcessingConsumer {

    private final DocumentService documentService;

    @KafkaListener(topics = "#{kafkaConfig.getFileProcessingTopic()}", groupId = "#{kafkaConfig.getFileProcessingGroupId()}")
    public void processTask(FileProcessingTask task) {
        try {
            documentService.processFileTask(task);
        } catch (RuntimeException error) {
            documentService.markVectorizationFailed(task.getFileMd5(), task.getUserId(), error);
            // 历史消息可能携带临时下载链接，只记录归属信息并继续交给 Kafka 重试。
            log.error("文件处理失败: fileMd5={}, userId={}", task.getFileMd5(), task.getUserId(), error);
            throw error;
        }
    }
}
