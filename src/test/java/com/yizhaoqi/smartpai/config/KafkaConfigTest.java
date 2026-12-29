package com.yizhaoqi.smartpai.config;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaConfigTest {
    @Test
    void newConsumerGroupsUseConfiguredStartingOffsetAndIgnoreAbortedUploads() {
        KafkaConfig config = new KafkaConfig();
        ReflectionTestUtils.setField(config, "autoOffsetReset", "earliest");
        ReflectionTestUtils.setField(config, "bootstrapServers", "localhost:9092");
        ReflectionTestUtils.setField(config, "fileProcessingGroupId", "test");
        ReflectionTestUtils.setField(config, "trustedPackages", "com.yizhaoqi.smartpai");
        assertThat(config.consumerFactory().getConfigurationProperties())
                .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .containsEntry(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
    }

    @Test
    void separateApplicationInstancesDoNotFenceEachOthersProducers() {
        assertThat(prefix()).isNotBlank().isNotEqualTo(prefix());
    }

    private String prefix() {
        KafkaConfig config = new KafkaConfig();
        ReflectionTestUtils.setField(config, "bootstrapServers", "localhost:9092");
        var factory = (DefaultKafkaProducerFactory<?, ?>) config.producerFactory();
        return factory.getTransactionIdPrefix();
    }
}
