package com.oaiss.chain.service;

import com.oaiss.chain.annotation.DistributedLock;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * DoubleAuctionService distributed lock tests (CON-01)
 * Verifies that executeMatching uses @DistributedLock instead of synchronized,
 * and that cancelOrder shares the same lock domain as matching (D-07).
 */
class DoubleAuctionServiceLockTest {

    @Test
    @DisplayName("executeMatching方法应有@DistributedLock注解")
    void executeMatchingShouldHaveDistributedLockAnnotation() throws NoSuchMethodException {
        // When
        Method method = DoubleAuctionService.class.getMethod("executeMatching");
        DistributedLock annotation = method.getAnnotation(DistributedLock.class);

        // Then
        assertThat(annotation)
                .as("executeMatching() must have @DistributedLock annotation for distributed concurrency control")
                .isNotNull();
    }

    @Test
    @DisplayName("@DistributedLock注解的key应为auction:matching")
    void distributedLockKeyShouldBeAuctionMatching() throws NoSuchMethodException {
        // When
        Method method = DoubleAuctionService.class.getMethod("executeMatching");
        DistributedLock annotation = method.getAnnotation(DistributedLock.class);

        // Then
        assertThat(annotation).isNotNull();
        assertThat(annotation.key())
                .as("@DistributedLock key must be 'auction:matching' for auction-specific locking")
                .isEqualTo("'auction:matching'");
    }

    @Test
    @DisplayName("@DistributedLock注解的expireTime应为30秒")
    void distributedLockExpireTimeShouldBe30() throws NoSuchMethodException {
        // When
        Method method = DoubleAuctionService.class.getMethod("executeMatching");
        DistributedLock annotation = method.getAnnotation(DistributedLock.class);

        // Then
        assertThat(annotation).isNotNull();
        assertThat(annotation.expireTime())
                .as("@DistributedLock expireTime must be 30 seconds")
                .isEqualTo(30);
    }

    @Test
    @DisplayName("@DistributedLock注解的waitTime应为0（非阻塞）")
    void distributedLockWaitTimeShouldBe0() throws NoSuchMethodException {
        // When
        Method method = DoubleAuctionService.class.getMethod("executeMatching");
        DistributedLock annotation = method.getAnnotation(DistributedLock.class);

        // Then
        assertThat(annotation).isNotNull();
        assertThat(annotation.waitTime())
                .as("@DistributedLock waitTime must be 0 (non-blocking, fail-fast)")
                .isEqualTo(0);
    }

    @Test
    @DisplayName("executeMatching方法不应有synchronized修饰符")
    void executeMatchingShouldNotBeSynchronized() throws NoSuchMethodException {
        // When
        Method method = DoubleAuctionService.class.getMethod("executeMatching");
        int modifiers = method.getModifiers();

        // Then
        assertFalse(java.lang.reflect.Modifier.isSynchronized(modifiers),
                "executeMatching() must NOT be synchronized — use @DistributedLock instead for multi-instance support");
    }

    @Test
    @DisplayName("cancelOrder方法应有@DistributedLock注解")
    void cancelOrderShouldHaveDistributedLockAnnotation() throws NoSuchMethodException {
        // When
        Method method = DoubleAuctionService.class.getMethod("cancelOrder", JwtUserDetails.class, Long.class);
        DistributedLock annotation = method.getAnnotation(DistributedLock.class);

        // Then
        assertThat(annotation)
                .as("cancelOrder() must have @DistributedLock annotation so cancellation serialises with matching")
                .isNotNull();
    }

    @Test
    @DisplayName("cancelOrder的锁键必须与executeMatching逐字相等（同一锁域）")
    void cancelOrderLockKeyMustEqualMatchingLockKey() throws NoSuchMethodException {
        // When
        Method cancelMethod = DoubleAuctionService.class.getMethod("cancelOrder", JwtUserDetails.class, Long.class);
        Method matchingMethod = DoubleAuctionService.class.getMethod("executeMatching");
        DistributedLock cancelLock = cancelMethod.getAnnotation(DistributedLock.class);
        DistributedLock matchingLock = matchingMethod.getAnnotation(DistributedLock.class);

        // Then - compare against the matching method's annotation, never a hardcoded literal:
        // changing either key alone must fail this assertion.
        assertThat(cancelLock).isNotNull();
        assertThat(matchingLock).isNotNull();
        assertThat(cancelLock.key())
                .as("cancelOrder must share the matching lock domain")
                .isEqualTo(matchingLock.key());
    }

    @Test
    @DisplayName("cancelOrder锁必须快速失败（waitTime=0）且与撮合同租期（expireTime=30）")
    void cancelOrderLockMustBeFailFast() throws NoSuchMethodException {
        // When
        Method cancelMethod = DoubleAuctionService.class.getMethod("cancelOrder", JwtUserDetails.class, Long.class);
        Method matchingMethod = DoubleAuctionService.class.getMethod("executeMatching");
        DistributedLock cancelLock = cancelMethod.getAnnotation(DistributedLock.class);
        DistributedLock matchingLock = matchingMethod.getAnnotation(DistributedLock.class);

        // Then
        assertThat(cancelLock).isNotNull();
        assertThat(matchingLock).isNotNull();
        assertThat(cancelLock.waitTime())
                .as("cancelOrder must fail fast while matching holds the lock (1009 OPERATION_IN_PROGRESS)")
                .isEqualTo(0);
        assertThat(cancelLock.expireTime())
                .as("cancelOrder lease must match the matching lease")
                .isEqualTo(30);
        assertThat(matchingLock.expireTime())
                .as("executeMatching lease is the reference value")
                .isEqualTo(30);
    }
}
