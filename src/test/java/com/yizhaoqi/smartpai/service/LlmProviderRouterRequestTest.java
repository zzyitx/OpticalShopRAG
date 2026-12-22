package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.config.AiProperties;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LlmProviderRouterRequestTest {

    @Test
    void streamingCoalescesTextAndKeepsBlockingCallbacksOffNetworkThreads() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            StringBuilder events = new StringBuilder();
            for (int index = 0; index < 100; index++) {
                events.append("data: {\"choices\":[{\"delta\":{\"content\":\"[")
                        .append(index).append("]\"}}]}\n\n");
            }
            String finished = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":100}}\n\ndata: [DONE]\n\n";
            byte[] response = (events.toString() + finished).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        LlmProviderRouter.StreamHandle handle = null;
        try {
            ModelProviderConfigService providers = mock(ModelProviderConfigService.class);
            when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(
                    new ModelProviderConfigService.ActiveProviderView("qwen", "test", "openai-compatible",
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "qwen-flash", "", null));
            LlmProviderRouter router = new LlmProviderRouter(new AiProperties(), mock(RateLimitService.class),
                    mock(UsageQuotaService.class), providers, mapper);
            CountDownLatch done = new CountDownLatch(1);
            AtomicInteger callbacks = new AtomicInteger();
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicReference<String> callbackThread = new AtomicReference<>();
            AtomicReference<LlmProviderRouter.ReActTurn> completed = new AtomicReference<>();
            StringBuilder visibleText = new StringBuilder();
            handle = router.streamReActTurn("test", List.of(Map.of("role", "user", "content", "ping")), List.of(), 256,
                    chunk -> {
                        callbacks.incrementAndGet();
                        callbackThread.set(Thread.currentThread().getName());
                        visibleText.append(chunk);
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }, failure -> { error.set(failure); done.countDown(); },
                    turn -> { completed.set(turn); done.countDown(); });
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertNull(error.get());
            assertNotNull(completed.get());
            StringBuilder expected = new StringBuilder();
            for (int index = 0; index < 100; index++) expected.append('[').append(index).append(']');
            assertEquals(expected.toString(), visibleText.toString());
            assertEquals(visibleText.toString(), completed.get().content());
            // Redis 快照更新不应随每个网络碎片逐次往返，也不能阻塞 Netty 的事件循环。
            assertTrue(callbacks.get() < 25, "100 个紧邻碎片应合并为少量正文回调，实际=" + callbacks.get());
            assertFalse(callbackThread.get().contains("reactor-http"));
        } finally {
            if (handle != null) handle.cancel();
            server.stop(0);
        }
    }

    @Test
    void deepSeekFlashDisablesImplicitThinkingForToolTurns() throws Exception {
        JsonNode request = captureRequest("deepseek-flash");
        assertEquals("disabled", request.path("thinking").path("type").asText());
        assertEquals(128, request.path("max_tokens").asInt());
    }

    @Test
    void deepSeekV4ProUsesTheSameBoundedToolTurnMode() throws Exception {
        assertEquals("disabled", captureRequest("deepseek-v4-pro").path("thinking").path("type").asText());
    }

    @Test
    void otherCompatibleModelsDoNotReceiveDeepSeekSpecificOptions() throws Exception {
        assertFalse(captureRequest("qwen-flash").has("thinking"));
        assertFalse(captureRequest("deepseek-r1:7b").has("thinking"));
    }

    private JsonNode captureRequest(String model) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 通过实际 HTTP 请求检查提供方协议，避免只验证内部 Map 的实现细节。
        server.createContext("/", exchange -> {
            captured.set(mapper.readTree(exchange.getRequestBody()));
            byte[] response = "{\"choices\":[{\"message\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ModelProviderConfigService providers = mock(ModelProviderConfigService.class);
            when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(
                    new ModelProviderConfigService.ActiveProviderView("deepseek", "test", "openai-compatible",
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", model, "", null));
            LlmProviderRouter router = new LlmProviderRouter(new AiProperties(), mock(RateLimitService.class),
                    mock(UsageQuotaService.class), providers, mapper);
            var result = router.completeReActTurn("test", List.of(Map.of("role", "user", "content", "ping")), List.of(), 128);
            assertEquals("ok", result.content());
            assertNotNull(captured.get());
            return captured.get();
        } finally {
            server.stop(0);
        }
    }
}
