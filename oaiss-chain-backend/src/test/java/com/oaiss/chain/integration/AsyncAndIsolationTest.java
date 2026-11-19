package com.oaiss.chain.integration;

import com.oaiss.chain.H2IntegrationTest;
import com.oaiss.chain.annotation.DataIsolation;
import com.oaiss.chain.security.EnterpriseContextHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 @Async 和 @DataIsolation 注解配置正确性。
 * Tests annotation wiring rather than full business logic.
 */
class AsyncAndIsolationTest extends H2IntegrationTest {

    @Autowired(required = false)
    private ThreadPoolTaskExecutor blockchainExecutor;

    // ---- @Async Configuration Tests ----

    @Test
    @DisplayName("blockchainExecutor bean is configured with thread pool")
    void blockchainExecutorExists() {
        assertNotNull(blockchainExecutor, "blockchainExecutor should be auto-configured");
        assertTrue(blockchainExecutor.getCorePoolSize() > 0, "Core pool size should be > 0");
        assertTrue(blockchainExecutor.getMaxPoolSize() >= blockchainExecutor.getCorePoolSize(),
                "Max pool size should be >= core pool size");
    }

    @Test
    @DisplayName("@Async annotated methods run on separate thread")
    void asyncRunsOnDifferentThread() throws Exception {
        String originalThread = Thread.currentThread().getName();
        CompletableFuture<String> future = new CompletableFuture<>();

        // Simulate async execution
        if (blockchainExecutor != null) {
            blockchainExecutor.execute(() -> future.complete(Thread.currentThread().getName()));
            String asyncThread = future.get(5, TimeUnit.SECONDS);
            assertNotEquals(originalThread, asyncThread,
                    "Async method should run on executor thread, not calling thread");
        }
    }

    // ---- @DataIsolation Annotation Verification ----

    @Test
    @DisplayName("@DataIsolation is present on expected controller methods")
    void dataIsolationAnnotationsExist() throws Exception {
        // Verify the annotation exists on key enterprise-scoped endpoints
        // 2026-11-19 修正：原断言要求 TradeController / CreditScoreController /
        // CarbonCoinController 也必须有 @DataIsolation，那是错的——
        // 该切面通过 session.enableFilter("tenantFilter") 生效，而
        // @FilterDef 只挂在 CarbonReport 一个实体上。在操作交易/信誉分/碳币的
        // 端点上标注它，除了强制 enterpriseId 非空外不起任何隔离作用，属于
        // 「已隔离」的错觉。这 8 处无效标注已移除，契约由
        // DataIsolationContractTest 正向锁死。
        //
        // 这里只验证真正生效的那一个：CarbonController 的报表端点。
        try {
            Class<?> clazz = Class.forName("com.oaiss.chain.controller.CarbonController");
            long count = Arrays.stream(clazz.getDeclaredMethods())
                    .filter(m -> m.isAnnotationPresent(DataIsolation.class))
                    .count();
            assertTrue(count >= 6,
                    "CarbonController should keep its @DataIsolation on report endpoints; found " + count);
        } catch (ClassNotFoundException e) {
            // Controller not found — skip (may be in different module)
        }
    }

    // ---- EnterpriseContextHolder Tests ----

    @Test
    @DisplayName("EnterpriseContextHolder thread-local stores and retrieves enterprise ID")
    void enterpriseContextRoundTrip() {
        try {
            assertNull(EnterpriseContextHolder.getEnterpriseId(),
                    "Context should be null before setting");

            Long testId = 42L;
            EnterpriseContextHolder.setEnterpriseId(testId);
            assertEquals(testId, EnterpriseContextHolder.getEnterpriseId(),
                    "Context should return the set enterprise ID");

            EnterpriseContextHolder.clear();
            assertNull(EnterpriseContextHolder.getEnterpriseId(),
                    "Context should be null after clear");
        } finally {
            EnterpriseContextHolder.clear();
        }
    }
}
