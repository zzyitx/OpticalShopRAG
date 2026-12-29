package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.config.AiProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LlmProviderRouterSettlementTest {
    private static final String MESSAGE = """
            {"content":"正文","reasoning_content":"推理","tool_calls":[
              {"id":"tool","type":"function","function":{"name":"lookup","arguments":"{}"}}]}
            """.replace("\n", "");
    private final UsageQuotaService usage = mock(UsageQuotaService.class);
    private final UsageQuotaService.TokenReservationBundle reservation = UsageQuotaService.TokenReservationBundle.of(
            "llm", "1", List.of(new UsageQuotaService.TokenReservation("llm", "1", "", "", 100, 100, 0, false, true)));
    private final CompletableFuture<LlmProviderRouter.ReActTurn> result = new CompletableFuture<>();
    private HttpServer server;
    private LlmProviderRouter router;
    private LlmProviderRouter.StreamHandle handle;
    private volatile int status = 200;

    @BeforeEach
    void start() throws Exception {
        var mapper = new ObjectMapper();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            boolean stream = mapper.readTree(exchange.getRequestBody()).path("stream").asBoolean();
            String payload = "{\"choices\":[{\"" + (stream ? "delta" : "message") + "\":" + MESSAGE
                    + "}],\"usage\":{\"prompt_tokens\":7}}";
            byte[] body = (stream ? "data: " + payload + "\n\ndata: [DONE]\n\n" : payload)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        var providers = mock(ModelProviderConfigService.class);
        when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(
                new ModelProviderConfigService.ActiveProviderView("test", "test", "openai-compatible",
                        "http://127.0.0.1:" + server.getAddress().getPort(), "test", "", null));
        var limits = mock(RateLimitService.class);
        when(limits.reserveLlmUsage(eq("1"), anyInt(), anyInt())).thenReturn(reservation);
        router = new LlmProviderRouter(new AiProperties(), limits, usage, providers, mapper);
        when(usage.estimateTextTokens("正文")).thenReturn(11);
        when(usage.estimateTextTokens("推理")).thenReturn(5);
        when(usage.estimateTextTokens(contains("lookup"))).thenReturn(3);
    }

    @AfterEach
    void stop() {
        if (handle != null) handle.cancel();
        server.stop(0);
    }

    private void stream() {
        handle = router.streamReActTurn("1", List.of(), List.of(), 100, chunk -> {},
                result::completeExceptionally, result::complete);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingUsageCountsTextReasoningAndToolArgumentsOnlyOnce(boolean streaming) throws Exception {
        if (streaming) stream();
        var turn = streaming ? result.get(5, TimeUnit.SECONDS)
                : router.completeReActTurn("1", List.of(), List.of(), 100);
        assertEquals("正文", turn.content());
        assertEquals(8 + 11 + 5 + 3, turn.completionTokens());
        verify(usage).settleReservation(reservation, 7 + turn.completionTokens());
        verify(usage).estimateTextTokens("正文");
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 503})
    void settlementFailureSignalsWaiterAndPreservesAnyProviderFailure(int responseStatus) {
        status = responseStatus;
        var failure = new IllegalStateException("结算失败");
        doThrow(failure).when(usage).settleReservation(eq(reservation), anyInt());
        stream();
        Throwable cause = assertThrows(ExecutionException.class, () -> result.get(4, TimeUnit.SECONDS)).getCause();
        if (status == 200) {
            assertSame(failure, cause);
        } else {
            assertInstanceOf(WebClientResponseException.class, cause);
            // WebClient 也会把调用链信息附在原始异常上。
            assertTrue(List.of(cause.getSuppressed()).contains(failure));
        }
        handle.cancel();
        verify(usage).settleReservation(eq(reservation), anyInt());
    }

    @Test
    void simultaneousStopRequestsCannotRepeatOrEscapeFailedSettlement() throws Exception {
        var failure = new IllegalStateException("停止时结算失败");
        doThrow(failure).when(usage).settleReservation(eq(reservation), anyInt());
        stream();
        CompletableFuture.allOf(CompletableFuture.runAsync(handle::cancel),
                CompletableFuture.runAsync(handle::cancel)).get(5, TimeUnit.SECONDS);
        assertSame(failure, assertThrows(ExecutionException.class, () -> result.get(4, TimeUnit.SECONDS)).getCause());
        verify(usage).settleReservation(eq(reservation), anyInt());
    }
}
