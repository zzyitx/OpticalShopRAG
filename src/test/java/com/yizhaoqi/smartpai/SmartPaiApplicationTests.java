package com.yizhaoqi.smartpai;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
class SmartPaiApplicationTests {

    // 上下文冒烟验证应用装配；真实 Kafka 连通性由运行验收负责，单测不连接本机 broker。
    @MockitoBean
    private KafkaAdmin kafkaAdmin;

    @MockitoBean
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @Test
    void contextLoads() {
    }

}
