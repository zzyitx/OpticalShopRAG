package com.yizhaoqi.smartpai;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.security.SecureRandom;
import java.util.Base64;

@SpringBootTest
class SmartPaiApplicationTests {

    @DynamicPropertySource
    static void configureModelEncryption(DynamicPropertyRegistry registry) {
        // 模型配置使用独立的临时 AES 密钥，不依赖开发环境或 JWT 密钥长度。
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        registry.add("model-provider.security.secret-key", () -> Base64.getEncoder().encodeToString(key));
    }

    // 上下文冒烟验证应用装配；真实 Kafka 连通性由运行验收负责，单测不连接本机 broker。
    @MockitoBean
    private KafkaAdmin kafkaAdmin;

    @MockitoBean
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @Test
    void contextLoads() {
    }

}
