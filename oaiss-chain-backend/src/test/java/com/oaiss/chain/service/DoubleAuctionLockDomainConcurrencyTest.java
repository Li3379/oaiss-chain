package com.oaiss.chain.service;

import com.oaiss.chain.aop.DistributedLockAspect;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.security.JwtUserDetails;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 撤单/撮合锁域并发回归测试（D-07）。
 *
 * <p>不启动 Spring 上下文：手动组装真实的 {@link DistributedLockAspect} 与内存锁实现，
 * 并用反射拿到的<b>真实方法</b>构造 join point。切面正是从 {@code signature.getMethod()}
 * 读取 {@code @DistributedLock}，因此断言直接消费生产注解——把 cancelOrder 的锁键改回
 * {@code auction:order:{userId}} 时，本类的撮合持锁用例必然变红。
 *
 * <p>断言中不出现硬编码的锁键字面量：键全部来自真实方法上的注解。
 */
class DoubleAuctionLockDomainConcurrencyTest {

    private static final long AWAIT_SECONDS = 5;

    private DistributedLockAspect aspect;
    private Method cancelMethod;
    private Method matchingMethod;
    private JwtUserDetails currentUser;

    @BeforeEach
    void setUp() throws NoSuchMethodException {
        aspect = new DistributedLockAspect(inMemoryLockService());
        cancelMethod = DoubleAuctionService.class.getMethod("cancelOrder", JwtUserDetails.class, Long.class);
        matchingMethod = DoubleAuctionService.class.getMethod("executeMatching");
        currentUser = new JwtUserDetails();
        currentUser.setUserId(1L);
        currentUser.setUsername("canceller");
    }

    @Test
    @DisplayName("撮合持锁期间撤单被 1009 拒绝，且 proceed 未被调用")
    void matchingHoldsLock_cancelIsRejected() throws Throwable {
        CountDownLatch matchingLocked = new CountDownLatch(1);
        CountDownLatch releaseMatching = new CountDownLatch(1);

        ProceedingJoinPoint matchingJoinPoint = mockJoinPoint(matchingMethod, new Object[0], invocation -> {
            matchingLocked.countDown();
            assertThat(releaseMatching.await(AWAIT_SECONDS, TimeUnit.SECONDS))
                    .as("matching holder must be released by the test")
                    .isTrue();
            return List.of();
        });
        ProceedingJoinPoint cancelJoinPoint = mockJoinPoint(
                cancelMethod, new Object[]{currentUser, 99L}, invocation -> "cancelled");

        AtomicReference<Throwable> matchingFailure = new AtomicReference<>();
        Thread matchingThread = new Thread(() -> {
            try {
                aspect.handleDistributedLock(matchingJoinPoint);
            } catch (Throwable t) {
                matchingFailure.set(t);
            }
        }, "matching-holder");
        matchingThread.start();

        try {
            assertThat(matchingLocked.await(AWAIT_SECONDS, TimeUnit.SECONDS))
                    .as("matching must hold the lock before cancellation is attempted")
                    .isTrue();

            assertThatThrownBy(() -> aspect.handleDistributedLock(cancelJoinPoint))
                    .as("cancel must fail fast while matching holds the same lock domain")
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("code", ErrorCode.OPERATION_IN_PROGRESS);
            verify(cancelJoinPoint, never()).proceed();
        } finally {
            releaseMatching.countDown();
            matchingThread.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS));
        }

        assertThat(matchingFailure.get())
                .as("matching holder must not fail while holding the lock")
                .isNull();
    }

    @Test
    @DisplayName("两个并发撤单只有一个进入临界区，maxInFlight 恒为 1")
    void twoConcurrentCancels_onlyOneProceeds() throws Throwable {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        Answer<Object> work = invocation -> {
            int current = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(current, Math::max);
            try {
                // 唯一允许的占位等待：制造两个撤单请求的重叠窗口。
                Thread.sleep(50);
            } finally {
                inFlight.decrementAndGet();
            }
            return "ok";
        };

        ProceedingJoinPoint firstCancel = mockJoinPoint(cancelMethod, new Object[]{currentUser, 1L}, work);
        ProceedingJoinPoint secondCancel = mockJoinPoint(cancelMethod, new Object[]{currentUser, 2L}, work);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        AtomicReference<Integer> rejectedCode = new AtomicReference<>();
        AtomicReference<Throwable> unexpected = new AtomicReference<>();

        Thread firstThread = new Thread(
                concurrentCancel(firstCancel, startGate, ready, succeeded, rejected, rejectedCode, unexpected),
                "cancel-1");
        Thread secondThread = new Thread(
                concurrentCancel(secondCancel, startGate, ready, succeeded, rejected, rejectedCode, unexpected),
                "cancel-2");
        firstThread.start();
        secondThread.start();

        assertThat(ready.await(AWAIT_SECONDS, TimeUnit.SECONDS))
                .as("both cancellation threads must be ready before the race starts")
                .isTrue();
        startGate.countDown();
        firstThread.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS));
        secondThread.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS));

        assertThat(unexpected.get())
                .as("no cancellation may fail with an unexpected error")
                .isNull();
        assertThat(succeeded.get())
                .as("exactly one of two concurrent cancellations may enter the critical section")
                .isEqualTo(1);
        assertThat(rejected.get())
                .as("the other cancellation must be rejected")
                .isEqualTo(1);
        assertThat(rejectedCode.get())
                .as("the rejected cancellation must fail fast with 1009")
                .isEqualTo(ErrorCode.OPERATION_IN_PROGRESS);
        assertThat(maxInFlight.get())
                .as("cancelOrder's lock must never admit two concurrent executions")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("锁释放后可再次以 cancelOrder 的注解进入临界区")
    void afterRelease_cancelProceeds() throws Throwable {
        ProceedingJoinPoint firstCancel = mockJoinPoint(cancelMethod, new Object[]{currentUser, 1L}, invocation -> "first");
        ProceedingJoinPoint secondCancel = mockJoinPoint(cancelMethod, new Object[]{currentUser, 2L}, invocation -> "ok");

        assertThat(aspect.handleDistributedLock(firstCancel)).isEqualTo("first");
        assertThat(aspect.handleDistributedLock(secondCancel)).isEqualTo("ok");

        verify(firstCancel).proceed();
        verify(secondCancel).proceed();
    }

    /**
     * 内存锁：语义与 RedisLockService 的 setIfAbsent / compare-and-delete 一致。
     * 覆写 tryLock 而非给 StringRedisTemplate 造桩，避免测试依赖 Redis 行为细节。
     */
    private static RedisLockService inMemoryLockService() {
        return new RedisLockService(null) {
            private final ConcurrentHashMap<String, String> locks = new ConcurrentHashMap<>();

            @Override
            public String tryLock(String lockKey, long expireTime, TimeUnit timeUnit) {
                String value = UUID.randomUUID().toString();
                return locks.putIfAbsent(lockKey, value) == null ? value : null;
            }

            @Override
            public boolean releaseLock(String lockKey, String lockValue) {
                return locks.remove(lockKey, lockValue);
            }
        };
    }

    private static ProceedingJoinPoint mockJoinPoint(Method method, Object[] args, Answer<Object> proceedAnswer)
            throws Throwable {
        ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
        MethodSignature signature = mock(MethodSignature.class);
        when(joinPoint.getSignature()).thenReturn(signature);
        when(signature.getMethod()).thenReturn(method);
        when(joinPoint.getArgs()).thenReturn(args);
        when(joinPoint.proceed()).thenAnswer(proceedAnswer);
        return joinPoint;
    }

    private Runnable concurrentCancel(ProceedingJoinPoint joinPoint,
                                      CountDownLatch startGate,
                                      CountDownLatch ready,
                                      AtomicInteger succeeded,
                                      AtomicInteger rejected,
                                      AtomicReference<Integer> rejectedCode,
                                      AtomicReference<Throwable> unexpected) {
        return () -> {
            ready.countDown();
            try {
                if (!startGate.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                    unexpected.set(new IllegalStateException("start gate was not released"));
                    return;
                }
                aspect.handleDistributedLock(joinPoint);
                succeeded.incrementAndGet();
            } catch (BusinessException e) {
                rejected.incrementAndGet();
                rejectedCode.set(e.getCode());
            } catch (Throwable t) {
                unexpected.set(t);
            }
        };
    }
}
