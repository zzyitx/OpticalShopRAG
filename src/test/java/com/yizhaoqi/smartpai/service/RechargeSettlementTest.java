package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.nativepay.NativePayService;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import com.yizhaoqi.smartpai.config.WxPayConfig;
import com.yizhaoqi.smartpai.controller.AdminController;
import com.yizhaoqi.smartpai.controller.RechargeController;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.RechargeOrder;
import com.yizhaoqi.smartpai.model.RechargeOrder.OrderStatus;
import com.yizhaoqi.smartpai.model.RechargePackage;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
import com.yizhaoqi.smartpai.repository.RechargeOrderRepository;
import com.yizhaoqi.smartpai.repository.RechargePackageRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.repository.UserTokenRecordRepository;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.wechat.pay.java.service.payments.model.Transaction.TradeStateEnum.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** H2 持久化订单和流水。支付渠道与 Redis 使用本地替身，事务边界与线上服务一致。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
@Import({RechargeService.class, UserTokenService.class, UsageQuotaProperties.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class RechargeSettlementTest {
    @Autowired RechargeService service;
    @Autowired RechargeOrderRepository orders;
    @Autowired RechargePackageRepository packages;
    @Autowired UserRepository users;
    @Autowired UserTokenRecordRepository ledger;
    @Autowired UserTokenService tokens;
    @Autowired UsageQuotaProperties quotas;
    @Autowired AutowireCapableBeanFactory beans;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean WxPayService wx;
    @MockitoBean StringRedisTemplate redis;
    private final Map<String, String> cache = new ConcurrentHashMap<>();
    private final MockHttpServletRequest notification = new MockHttpServletRequest();
    private RechargeController controller;
    private final Transaction transaction = new Transaction();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        orders.deleteAll();
        packages.deleteAll();
        ledger.deleteAll();
        JwtUtils jwt = mock(JwtUtils.class);
        when(jwt.extractUserIdFromToken("owner")).thenReturn("42");
        when(jwt.extractUserIdFromToken("other")).thenReturn("43");
        controller = new RechargeController(service, jwt);

        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(i -> cache.get(i.getArgument(0)));
        when(values.setIfAbsent(anyString(), anyString())).thenAnswer(i ->
                cache.putIfAbsent(i.getArgument(0), i.getArgument(1)) == null);
        when(values.increment(anyString(), anyLong())).thenAnswer(i -> Long.parseLong(cache.merge(
                i.getArgument(0), i.getArgument(1).toString(),
                (a, b) -> Long.toString(Long.parseLong(a) + Long.parseLong(b)))));
        when(redis.delete(anyString())).thenAnswer(i -> cache.remove(i.getArgument(0)) != null);
        cache.put("user:token:llm:42", "0");
        cache.put("user:token:embedding:42", "0");

        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(50);
        transaction.setAmount(amount);
        transaction.setAppid("app");
        transaction.setMchid("merchant");
        transaction.setTradeState(SUCCESS);
        transaction.setTransactionId("tx");
        transaction.setOutTradeNo("order");
        transaction.setSuccessTime("2026-12-29T11:10:00+08:00");
    }

    private WxPayService.PayCallbackBo response() {
        // 只替换 SDK 的网络请求，金额与时间仍经生产适配器解析。
        WxPayConfig config = new WxPayConfig();
        config.setAppId("app");
        config.setMerchantId("merchant");
        WxPayService adapter = new WxPayService(config);
        NativePayService client = mock(NativePayService.class);
        when(client.queryOrderByOutTradeNo(any())).thenReturn(transaction);
        ReflectionTestUtils.setField(adapter, "nativePayService", client);
        return adapter.queryOrder("order");
    }

    private RechargeOrder createOrder(long llm, long embedding) {
        RechargeOrder order = new RechargeOrder();
        order.setUserId("42");
        order.setTradeNo("order");
        order.setStatus(OrderStatus.NOT_PAY);
        order.setAmount(50L);
        order.setPackageId(0);
        order.setLlmToken(llm);
        order.setEmbeddingToken(embedding);
        return orders.saveAndFlush(order);
    }

    @Test
    void concurrentPollAndNotificationIssueEachCreditOnceAndIgnoreLateFailure() throws Exception {
        RechargeOrder order = createOrder(30, 90);
        var success = response();
        CyclicBarrier ready = new CyclicBarrier(2);
        when(wx.queryOrder("order")).thenAnswer(i -> { ready.await(5, TimeUnit.SECONDS); return success; });
        when(wx.payCallback(notification)).thenAnswer(i -> { ready.await(5, TimeUnit.SECONDS); return success; });
        var threads = Executors.newFixedThreadPool(2);
        try {
            var poll = threads.submit(() -> controller.getOrderDetail("Bearer owner", "order"));
            var callback = threads.submit(() -> service.handlePayCallback(notification));
            assertEquals(200, poll.get(10, TimeUnit.SECONDS).getStatusCode().value());
            callback.get(10, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
        transaction.setTradeState(CLOSED);
        doReturn(success, response()).when(wx).payCallback(notification);
        service.handlePayCallback(notification);
        service.handlePayCallback(notification);
        doReturn(success).when(wx).queryOrder("order");
        assertEquals(200, controller.getOrderDetail("Bearer owner", "order").getStatusCode().value());
        assertEquals(2, ledger.count());
        assertEquals(30, tokens.getLlmTokenBalance("42"));
        assertEquals(90, tokens.getEmbeddingTokenBalance("42"));
        RechargeOrder settled = orders.findById(order.getId()).orElseThrow();
        assertEquals(OrderStatus.SUCCEED, settled.getStatus());
        assertEquals(LocalDateTime.of(2026, 12, 29, 11, 10), settled.getPayTime());
    }

    @Test
    void wrongOwnerNeverReachesChannelOrCreditsWallet() {
        createOrder(10, 20);
        var success = response();
        when(wx.queryOrder("order")).thenReturn(success);
        assertEquals(403, controller.getOrderDetail("Bearer other", "order").getStatusCode().value());
        verifyNoInteractions(wx);
        assertEquals(0, ledger.count());
    }

    @ParameterizedTest
    @CsvSource({"10,0", "0,20"})
    void oneTokenPackageOnlyGrantsItsPositiveEntitlement(long llm, long embedding) {
        createOrder(llm, embedding);
        var success = response();
        when(wx.payCallback(notification)).thenReturn(success);
        service.handlePayCallback(notification);
        assertEquals(1, ledger.count());
        assertEquals(llm, tokens.getLlmTokenBalance("42"));
        assertEquals(embedding, tokens.getEmbeddingTokenBalance("42"));
    }

    @Test
    void amountMismatchLeavesOrderUnpaidAndWalletUntouched() {
        RechargeOrder order = createOrder(10, 20);
        transaction.getAmount().setTotal(1);
        var mismatch = response();
        when(wx.payCallback(notification)).thenReturn(mismatch);
        assertThrows(CustomException.class, () -> service.handlePayCallback(notification));
        assertEquals(OrderStatus.NOT_PAY, orders.findById(order.getId()).orElseThrow().getStatus());
        assertEquals(0, ledger.count());
    }

    @Test
    void merchantApplicationAndCurrencyMustMatch() {
        transaction.setMchid("other");
        assertThrows(CustomException.class, this::response);
        transaction.setMchid("merchant");
        transaction.setAppid("other");
        assertThrows(CustomException.class, this::response);
        transaction.setAppid("app");
        transaction.getAmount().setCurrency("USD");
        assertThrows(CustomException.class, this::response);
    }

    @Test
    void failingSecondCreditRollsBackFirstCreditAndOrder() {
        RechargeOrder order = createOrder(10, 20);
        cache.put("user:token:embedding:42", Long.toString(Long.MAX_VALUE));
        var success = response();
        when(wx.payCallback(notification)).thenReturn(success);
        assertThrows(CustomException.class, () -> service.handlePayCallback(notification));
        assertEquals(OrderStatus.NOT_PAY, orders.findById(order.getId()).orElseThrow().getStatus());
        assertEquals(0, ledger.count());
        assertEquals("0", cache.get("user:token:llm:42"));
    }

    @Test
    void manualCreditAlsoRollsBackBothEntitlementsIfOneWouldOverflow() throws Exception {
        var admin = createAdmin();
        JwtUtils jwt = mock(JwtUtils.class);
        when(jwt.extractUsernameFromToken("admin")).thenReturn(admin.getUsername());
        AdminController route = new AdminController();
        ReflectionTestUtils.setField(route, "userRepository", users);
        ReflectionTestUtils.setField(route, "jwtUtils", jwt);
        ReflectionTestUtils.setField(route, "userTokenService", tokens);
        cache.put("user:token:llm:" + admin.getId(), "0");
        cache.put("user:token:embedding:" + admin.getId(), Long.toString(Long.MAX_VALUE));
        MockMvcBuilders.standaloneSetup(route).build().perform(
                post("/api/v1/admin/users/{id}/tokens/add", admin.getId())
                        .header("Authorization", "Bearer admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"llmToken\":10,\"embeddingToken\":20}"))
                .andExpect(status().isBadRequest());
        assertEquals(0, ledger.count());
        assertEquals("0", cache.get("user:token:llm:" + admin.getId()));
    }

    private User createAdmin() {
        User admin = new User();
        admin.setUsername("admin-" + users.count());
        admin.setPassword("unused");
        admin.setRole(User.Role.ADMIN);
        return users.saveAndFlush(admin);
    }

    @Test
    void parallelFirstConsumptionProducesOneDailyRecordWithBothRequests() throws Exception {
        String userId = createAdmin().getId().toString();
        cache.put("user:token:llm:" + userId, "0");
        var threads = Executors.newFixedThreadPool(2);
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try {
            var first = threads.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                tokens.consumeLlmTokens(userId, 5);
                written.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }));
            assertTrue(written.await(5, TimeUnit.SECONDS));
            var second = threads.submit(() -> {
                started.countDown();
                tokens.consumeLlmTokens(userId, 9);
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(300, TimeUnit.MILLISECONDS));
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
        assertEquals(1, ledger.count());
        var aggregate = ledger.findAll().get(0);
        assertEquals(14, aggregate.getAmount());
        assertEquals(2, aggregate.getRequestCount());
        assertEquals(-14, aggregate.getBalanceAfter());
        assertEquals(-14, tokens.getLlmTokenBalance(userId));
    }

    @Test
    void firstGrantAndConcurrentCreditAreSerializedAndStaleRedisCannotOverrideLedger() throws Exception {
        String userId = createAdmin().getId().toString();
        long original = quotas.getLlm().getInitTokens();
        quotas.getLlm().setInitTokens(50);
        var pool = Executors.newFixedThreadPool(2);
        CountDownLatch granted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try {
            var reader = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                assertEquals(50, tokens.getLlmTokenBalance(userId));
                granted.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }));
            assertTrue(granted.await(5, TimeUnit.SECONDS));
            assertFalse(cache.containsKey("user:token:llm:" + userId), "不能发布未提交的赠送");
            var credit = pool.submit(() -> {
                started.countDown();
                tokens.addTokens(userId, 9, 0, "测试", "");
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> credit.get(300, TimeUnit.MILLISECONDS));
            release.countDown();
            reader.get(5, TimeUnit.SECONDS);
            credit.get(5, TimeUnit.SECONDS);
            cache.put("user:token:llm:" + userId, "50");
            assertEquals(59, tokens.getLlmTokenBalance(userId));
            assertEquals(2, ledger.count());
            var record = ledger.findAll().stream().filter(r -> r.getAmount() == 9).findFirst().orElseThrow();
            assertEquals(50, record.getBalanceBefore());
            assertEquals(59, record.getBalanceAfter());
        } finally {
            release.countDown();
            pool.shutdownNow();
            quotas.getLlm().setInitTokens(original);
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {-7, 0, 25})
    void legacyOnlyBalanceIsCarriedForwardOnceWithoutASecondGift(long initial) {
        String userId = createAdmin().getId().toString();
        long original = quotas.getLlm().getInitTokens();
        quotas.getLlm().setInitTokens(50);
        try {
            cache.put("user:token:llm:" + userId, Long.toString(initial));
            assertEquals(initial, tokens.getLlmTokenBalance(userId));
            assertEquals(0, ledger.count());
            tokens.addTokens(userId, 10, 0, "测试", "");
            cache.clear();
            assertEquals(initial + 10, tokens.getLlmTokenBalance(userId));
            assertTrue(ledger.findAll().stream().noneMatch(r -> "注册赠送".equals(r.getReason())));
        } finally {
            quotas.getLlm().setInitTokens(original);
        }
    }

    @Test
    void rolledBackConsumptionLeavesCacheUnchangedAndCommittedOverdraftSurvivesEviction() {
        var quota = new UsageBalanceQuotaService(redis, new UsageQuotaProperties(), tokens);
        var reservation = new UsageQuotaService.TokenReservation("llm", "42", "", "", 5, 5, 0, false, true);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            quota.settleReservation(reservation, 5);
            status.setRollbackOnly();
        });
        assertEquals(0, ledger.count());
        assertEquals("0", cache.get("user:token:llm:42"));
        assertNull(cache.get("quota:llm:requests:user:42"));
        quota.settleReservation(reservation, 5);
        assertEquals("1", cache.get("quota:llm:requests:user:42"));
        cache.clear();
        assertEquals(-5, tokens.getLlmTokenBalance("42"));
        assertEquals(UserTokenRecord.ChangeType.CONSUME, ledger.findAll().get(0).getChangeType());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelBatchesSeePriorChargeEvenIfDocumentLaterRollsBack(boolean includeUsage) throws Exception {
        String userId = createAdmin().getId().toString();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/embeddings", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            byte[] body = """
                    {"data":[{"embedding":[1]}],"usage":{"total_tokens":14}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        long originalGift = quotas.getEmbedding().getInitTokens();
        try {
            quotas.getEmbedding().setInitTokens(40);
            var quota = new UsageBalanceQuotaService(redis, quotas, tokens);
            var limits = mock(RateLimitService.class);
            when(limits.reserveEmbeddingUploadUsage(eq(userId), anyList())).thenAnswer(call ->
                    quota.reserveEmbeddingTokensWithGlobalBudget(userId, call.getArgument(1), "embedding-upload",
                            "", "", 0, 0, 0, 0));
            var providers = mock(ModelProviderConfigService.class);
            when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_EMBEDDING)).thenReturn(
                    new ModelProviderConfigService.ActiveProviderView("test", "test", "test",
                            "http://127.0.0.1:" + server.getAddress().getPort(), "test", null, 1));
            var client = new EmbeddingClient(new ObjectMapper(), limits, quota, providers);
            ReflectionTestUtils.setField(client, "batchSize", 1);
            // 使用容器的事务代理，模拟文件重建在已打开事务内发起多个模型批次。
            var embeddings = (EmbeddingClient) beans.initializeBean(client, "testEmbeddingClient");
            List<String> inputs = List.of("a", "b", "c");
            var error = assertThrows(RuntimeException.class, () ->
                    new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                        if (includeUsage) {
                            embeddings.embedWithUsage(inputs, userId, EmbeddingClient.UsageType.UPLOAD);
                        } else {
                            embeddings.embed(inputs, userId, EmbeddingClient.UsageType.UPLOAD);
                        }
                    }));
            assertTrue(error.getMessage().contains("余额不足"), error::getMessage);
            assertEquals(2, calls.get(), "第三批余额不足，不能向模型发出请求");
            cache.clear();
            assertEquals(12, tokens.getEmbeddingTokenBalance(userId));
            assertEquals(2, ledger.count(), "首次赠送一笔、两次已用量聚合为一笔");
            var consumed = ledger.findAll().stream()
                    .filter(r -> r.getChangeType() == UserTokenRecord.ChangeType.CONSUME).findFirst().orElseThrow();
            assertEquals(2, consumed.getRequestCount());
            assertEquals(28, consumed.getAmount());
            assertEquals(12, consumed.getBalanceAfter());
        } finally {
            quotas.getEmbedding().setInitTokens(originalGift);
            server.stop(0);
        }
    }

    @Test
    void pollPersistsPendingAndFailedStatesWithoutGrants() {
        RechargeOrder order = createOrder(10, 20);
        transaction.setTradeState(USERPAYING);
        var pending = response();
        transaction.setTradeState(CLOSED);
        var closed = response();
        when(wx.queryOrder("order")).thenReturn(pending, closed);
        controller.getOrderDetail("Bearer owner", "order");
        assertEquals(OrderStatus.PAYING, orders.findById(order.getId()).orElseThrow().getStatus());
        controller.getOrderDetail("Bearer owner", "order");
        assertEquals(OrderStatus.FAIL, orders.findById(order.getId()).orElseThrow().getStatus());
        assertEquals(0, ledger.count());
    }

    @Test
    void rejectsInternalDisabledDeletedOrOversizedPackageBeforePayment() {
        RechargePackage pkg = new RechargePackage();
        pkg.setPackageName("test");
        pkg.setPackagePrice(1L);
        pkg.setLlmToken(Long.MAX_VALUE);
        pkg.setEmbeddingToken(0L);
        packages.saveAndFlush(pkg);
        assertThrows(CustomException.class, () -> service.createRechargeOrder("42", null, 2L));
        assertThrows(CustomException.class, () -> service.createRechargeOrder("42", pkg.getId(), null));
        pkg.setPackagePrice(100L);
        pkg.setEnabled(false);
        packages.saveAndFlush(pkg);
        assertThrows(CustomException.class, () -> service.createRechargeOrder("42", pkg.getId(), null));
        pkg.setEnabled(true);
        pkg.setDeleted(true);
        packages.saveAndFlush(pkg);
        assertThrows(CustomException.class, () -> service.createRechargeOrder("42", pkg.getId(), null));
        pkg.setDeleted(false);
        pkg.setPackagePrice(Integer.MAX_VALUE + 1L);
        packages.saveAndFlush(pkg);
        assertThrows(CustomException.class, () -> service.createRechargeOrder("42", pkg.getId(), null));
        assertEquals(0, orders.count());
        verifyNoInteractions(wx);
    }

    @Test
    void invalidAmountReturnsBadRequest() {
        var request = new RechargeController.CreateRechargeOrderRequest(null, Integer.MAX_VALUE + 1L);
        assertEquals(400, controller.createRechargeOrder("Bearer owner", request).getStatusCode().value());
        verifyNoInteractions(wx);
    }
}
