package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreInboundOrder;
import com.yizhaoqi.smartpai.model.StoreOutboundOrder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StoreOrderLockRepositoryTest {

    private static final Duration START_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration BLOCK_ASSERTION_WINDOW = Duration.ofMillis(500);
    private static final Duration COMPLETION_TIMEOUT = Duration.ofSeconds(5);

    @Autowired
    private StoreInboundOrderRepository inboundOrderRepository;

    @Autowired
    private StoreOutboundOrderRepository outboundOrderRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void inboundOrderWriteLockMustBlockASecondTransaction() throws Exception {
        Long orderId = inNewTransaction(() -> {
            StoreInboundOrder order = new StoreInboundOrder();
            order.setOrderNo("IN-LOCK-001");
            order.setInboundType(StoreInboundOrder.InboundType.PURCHASE);
            order.setStatus(StoreInboundOrder.InboundStatus.DRAFT);
            order.setCreatedBy("test");
            return inboundOrderRepository.saveAndFlush(order).getId();
        });

        assertWriteLockBlocks(orderId, inboundOrderRepository::findByIdForUpdate);
    }

    @Test
    void outboundOrderWriteLockMustBlockASecondTransaction() throws Exception {
        Long orderId = inNewTransaction(() -> {
            StoreOutboundOrder order = new StoreOutboundOrder();
            order.setOrderNo("OUT-LOCK-001");
            order.setOutboundType(StoreOutboundOrder.OutboundType.SALE);
            order.setStatus(StoreOutboundOrder.OutboundStatus.DRAFT);
            order.setCreatedBy("test");
            return outboundOrderRepository.saveAndFlush(order).getId();
        });

        assertWriteLockBlocks(orderId, outboundOrderRepository::findByIdForUpdate);
    }

    private void assertWriteLockBlocks(Long orderId, LongFunction<Optional<?>> lockQuery) throws Exception {
        CountDownLatch firstLockAcquired = new CountDownLatch(1);
        CountDownLatch releaseFirstTransaction = new CountDownLatch(1);
        CountDownLatch secondTransactionReady = new CountDownLatch(1);
        CountDownLatch startSecondLockCall = new CountDownLatch(1);
        CountDownLatch secondLockInvocationEntered = new CountDownLatch(1);
        ThreadPoolExecutor executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
        assertEquals(2, executor.prestartAllCoreThreads(), "锁测试必须先启动两个工作线程，避免把线程启动时间误判为数据库阻塞");
        Future<?> firstTransaction = null;
        Future<?> secondTransaction = null;

        try {
            firstTransaction = executor.submit(() -> inNewTransaction(() -> {
                assertTrue(lockQuery.apply(orderId).isPresent(), "第一事务必须锁定已存在的单据");
                firstLockAcquired.countDown();
                assertTrue(await(releaseFirstTransaction, COMPLETION_TIMEOUT),
                        "第一事务等待释放锁超时");
                return null;
            }));
            assertTrue(firstLockAcquired.await(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "第一事务未在限定时间内取得单据锁");

            secondTransaction = executor.submit(() -> inNewTransaction(() -> {
                secondTransactionReady.countDown();
                assertTrue(await(startSecondLockCall, START_TIMEOUT),
                        "第二事务等待发起锁查询超时");
                // 信号紧贴仓储代理调用；信号返回到方法调用之间仍存在无法完全消除的极小 JVM 调度窗口。
                secondLockInvocationEntered.countDown();
                assertTrue(lockQuery.apply(orderId).isPresent(), "第二事务必须在锁释放后读到同一单据");
                return null;
            }));
            assertTrue(secondTransactionReady.await(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "第二事务未在限定时间内进入事务回调");
            startSecondLockCall.countDown();
            assertTrue(secondLockInvocationEntered.await(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "第二事务未在限定时间内进入仓储锁查询调用");

            Future<?> blockedTransaction = secondTransaction;
            assertThrows(TimeoutException.class,
                    () -> blockedTransaction.get(BLOCK_ASSERTION_WINDOW.toMillis(), TimeUnit.MILLISECONDS),
                    "第二事务不应在第一事务释放同一单据锁之前完成");

            releaseFirstTransaction.countDown();
            firstTransaction.get(COMPLETION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            secondTransaction.get(COMPLETION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            releaseFirstTransaction.countDown();
            startSecondLockCall.countDown();
            if (firstTransaction != null && !firstTransaction.isDone()) {
                firstTransaction.cancel(true);
            }
            if (secondTransaction != null && !secondTransaction.isDone()) {
                secondTransaction.cancel(true);
            }
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(COMPLETION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "锁测试线程池未在限定时间内结束");
        }
    }

    private <T> T inNewTransaction(java.util.concurrent.Callable<T> callback) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
        return template.execute(status -> {
            try {
                return callback.call();
            } catch (RuntimeException | Error exception) {
                throw exception;
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private boolean await(CountDownLatch latch, Duration timeout) {
        try {
            return latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待事务同步信号时被中断", exception);
        }
    }
}
