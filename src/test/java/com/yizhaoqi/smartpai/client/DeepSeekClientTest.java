package com.yizhaoqi.smartpai.client;

import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.config.AiProperties;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.exception.RateLimitExceededException;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import com.yizhaoqi.smartpai.service.RateLimitService;
import com.yizhaoqi.smartpai.service.UsageQuotaService;
import com.yizhaoqi.smartpai.service.UsageQuotaService.TokenReservation;
import com.yizhaoqi.smartpai.service.UsageQuotaService.TokenReservationBundle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig({DeepSeekClient.class, AiProperties.class})
@TestPropertySource(properties = {"deepseek.api.url=http://127.0.0.1:1", "deepseek.api.key=", "deepseek.api.model=test"})
class DeepSeekClientTest {
    @Autowired DeepSeekClient client;
    @MockitoBean UsageQuotaService usage;
    @MockitoBean RateLimitService limits;
    @MockitoBean ModelProviderConfigService providers;
    private final List<SearchResult> source = List.of(new SearchResult("file", 1, "内容", 1.0, "说明"));
    private final TokenReservationBundle bundle = TokenReservationBundle.of("llm", "1", List.of(
            new TokenReservation("llm", "1", "", "", 20, 20, 0, false, true),
            new TokenReservation("llm-global-minute", "global", "minute", "", 20, 20, 0, false, false),
            new TokenReservation("llm-global-day", "global", "day", "", 20, 20, 0, false, false)));
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private volatile int status = 200;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = """
                    data: {"choices":[{"delta":{"content":"摘要"}}],"usage":{"prompt_tokens":3,"completion_tokens":5}}

                    data: [DONE]

                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(
                new ModelProviderConfigService.ActiveProviderView("test", "test", "openai-compatible",
                        "http://127.0.0.1:" + server.getAddress().getPort(), "test", "", null));
        when(usage.estimateChatTokens(anyList())).thenReturn(12);
        when(limits.reserveLlmUsage("1", 12, 2000)).thenReturn(bundle);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void summaryReservesAndSettlesCombinedBudget() {
        StringBuilder chunks = new StringBuilder();
        assertEquals("摘要", client.summarize("1", "主题", source, chunks::append));
        assertEquals("摘要", chunks.toString());
        verify(limits).reserveLlmUsage("1", 12, 2000);
        verify(usage).settleReservation(bundle, 8);
        verify(usage, never()).abortReservation(bundle);
    }

    @Test
    void exhaustedGlobalBudgetStopsBeforeNetwork() {
        when(limits.reserveLlmUsage("1", 12, 2000)).thenThrow(new RateLimitExceededException("全网预算不足", 1));
        assertThrows(RateLimitExceededException.class, () -> client.summarize("1", "主题", source, null));
        assertEquals(0, requests.get());
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 503})
    void failedSettlementDoesNotLeaveCallerWaiting(int responseStatus) {
        status = responseStatus;
        var failure = new IllegalStateException("结算失败");
        doThrow(failure).when(usage).settleReservation(eq(bundle), anyInt());
        var error = assertTimeoutPreemptively(Duration.ofSeconds(4), () ->
                assertThrows(RuntimeException.class, () -> client.summarize("1", "主题", source, null)));
        if (status == 200) {
            assertSame(failure, error.getCause());
        } else {
            assertInstanceOf(WebClientResponseException.class, error.getCause());
            assertTrue(List.of(error.getCause().getSuppressed()).contains(failure));
        }
        verify(usage).settleReservation(eq(bundle), anyInt());
        verify(usage, never()).abortReservation(bundle);
    }

    @Test
    void interruptWhileFinalChunkIsBeingDeliveredOnlySettlesOnce() throws Exception {
        CountDownLatch delivering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                client.summarize("1", "主题", source, chunk -> {
                    delivering.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (RuntimeException e) {
                error.set(e);
            }
        });
        worker.start();
        try {
            assertTrue(delivering.await(5, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(3000);
            assertFalse(worker.isAlive());
            assertNotNull(error.get());
            verify(usage).settleReservation(bundle, 8);
            verify(usage, never()).abortReservation(bundle);
        } finally {
            release.countDown();
        }
    }
}
