package com.oaiss.chain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 登录失败计数与锁定。
 *
 * <p><b>为什么这个测试必须存在：</b>这是防在线爆破的唯一闸门。它的行为是
 * 「Redis 计数到 5 就锁 15 分钟」，而 Redis 不可用时**必须**降级到进程内计数，
 * 不能当成「没有任何失败」放行——否则打掉 Redis 就等于解除了防爆破。</p>
 *
 * <p><b>本测试守的三条语义：</b></p>
 * <ol>
 *   <li>阈值边界：第 4 次不锁、第 5 次锁（差一错误会让有效次数变成 6 或 4）；</li>
 *   <li>Redis 故障降级：异常后计数不丢，锁定仍生效；</li>
 *   <li>成功登录清零：必须同时清 Redis 与本地表，否则「解锁后立刻又被锁」。</li>
 * </ol>
 */
@DisplayName("LoginAttemptService 登录失败锁定")
class LoginAttemptServiceTest {

    private static final String USER = "enterprise001";

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private LoginAttemptService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        service = new LoginAttemptService(redisTemplate);
    }

    @Nested
    @DisplayName("Redis 可用时的阈值边界")
    class RedisHealthy {

        @Test
        @DisplayName("第 4 次失败仍未锁定（阈值是 5，不是 4）")
        void fourAttemptsDoNotLock() {
            when(valueOps.get("login_fail:" + USER)).thenReturn("4");

            assertThat(service.isBlocked(USER)).isFalse();
        }

        @Test
        @DisplayName("第 5 次失败即锁定（边界包含）")
        void fiveAttemptsLock() {
            when(valueOps.get("login_fail:" + USER)).thenReturn("5");

            assertThat(service.isBlocked(USER)).isTrue();
        }

        @Test
        @DisplayName("超过阈值仍锁定（不因计数更大而回退）")
        void beyondThresholdStaysLocked() {
            when(valueOps.get("login_fail:" + USER)).thenReturn("9");

            assertThat(service.isBlocked(USER)).isTrue();
        }

        @Test
        @DisplayName("从未失败过则放行")
        void noRecordAllows() {
            when(valueOps.get("login_fail:" + USER)).thenReturn(null);

            assertThat(service.isBlocked(USER)).isFalse();
        }

        @Test
        @DisplayName("首次失败时设置 15 分钟 TTL（只设一次，不每次刷新）")
        void firstFailureSetsExpiryOnlyOnce() {
            when(valueOps.increment("login_fail:" + USER)).thenReturn(1L);

            int attempts = service.recordFailedAttempt(USER);

            assertThat(attempts).isEqualTo(1);
            verify(redisTemplate, times(1)).expire(eq("login_fail:" + USER), eq(15L), eq(TimeUnit.MINUTES));
        }

        @Test
        @DisplayName("非首次失败不重设 TTL（否则攻击者能无限续期锁）")
        void subsequentFailuresDoNotResetExpiry() {
            when(valueOps.increment("login_fail:" + USER)).thenReturn(3L);

            int attempts = service.recordFailedAttempt(USER);

            assertThat(attempts).isEqualTo(3);
            verify(redisTemplate, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
        }

        @Test
        @DisplayName("登录成功清除计数：Redis 键被删")
        void clearDeletesRedisKey() {
            service.clearFailedAttempts(USER);

            verify(redisTemplate, times(1)).delete("login_fail:" + USER);
        }

        @Test
        @DisplayName("阈值常量对外暴露为 5（UI 提示与后端判据同源）")
        void maxAttemptsIsFive() {
            assertThat(service.getMaxLoginAttempts()).isEqualTo(5);
        }

        // ==================== 剩余等待分钟数（read-only，不写键不改 TTL） ====================

        @Test
        @DisplayName("剩余 TTL 900s → 15 分钟（整窗）")
        void remainingFullWindow() {
            when(valueOps.get("login_fail:" + USER)).thenReturn("5");
            when(redisTemplate.getExpire("login_fail:" + USER, TimeUnit.SECONDS)).thenReturn(900L);

            assertThat(service.isBlocked(USER)).isTrue();
            assertThat(service.getLockRemainingMinutes(USER)).isEqualTo(15L);
        }

        @Test
        @DisplayName("剩余 TTL 899s → 15 分钟（向上取整，不向下抹掉一分钟）")
        void remainingRoundsUp() {
            when(valueOps.get("login_fail:" + USER)).thenReturn("5");
            when(redisTemplate.getExpire("login_fail:" + USER, TimeUnit.SECONDS)).thenReturn(899L);

            assertThat(service.getLockRemainingMinutes(USER)).isEqualTo(15L);
        }

        @Test
        @DisplayName("剩余 TTL 61s → 2 分钟（ceil 61/60）")
        void remainingRoundsToTwo() {
            when(valueOps.get("login_fail:" + USER)).thenReturn("5");
            when(redisTemplate.getExpire("login_fail:" + USER, TimeUnit.SECONDS)).thenReturn(61L);

            assertThat(service.getLockRemainingMinutes(USER)).isEqualTo(2L);
        }

        @Test
        @DisplayName("剩余 TTL 1s → 1 分钟，绝不是 0（锁定时不得提示「还需等待 0 分钟」）")
        void remainingNeverZeroWhileLocked() {
            when(valueOps.get("login_fail:" + USER)).thenReturn("5");
            when(redisTemplate.getExpire("login_fail:" + USER, TimeUnit.SECONDS)).thenReturn(1L);

            assertThat(service.isBlocked(USER)).isTrue();
            assertThat(service.getLockRemainingMinutes(USER)).isEqualTo(1L);
        }

        @Test
        @DisplayName("键已消失（getExpire=-2）且本地无记录 → 0 分钟")
        void remainingZeroWhenKeyGone() {
            when(valueOps.get("login_fail:" + USER)).thenReturn(null);
            when(redisTemplate.getExpire("login_fail:" + USER, TimeUnit.SECONDS)).thenReturn(-2L);

            assertThat(service.isBlocked(USER)).isFalse();
            assertThat(service.getLockRemainingMinutes(USER)).isZero();
        }

        @Test
        @DisplayName("键存在但无 TTL（getExpire=-1）→ 按整窗 15 分钟兜底，而不是放行")
        void remainingFullWindowWhenNoTtl() {
            when(redisTemplate.getExpire("login_fail:" + USER, TimeUnit.SECONDS)).thenReturn(-1L);

            // 无 TTL 时 isBlocked 的判据仍是计数（这里无计数），两者不矛盾
            assertThat(service.isBlocked(USER)).isFalse();
            assertThat(service.getLockRemainingMinutes(USER)).isEqualTo(15L);
        }

        @Test
        @DisplayName("查询剩余分钟数不得写键、不得改 TTL（锁窗起点仍由首次失败决定）")
        void remainingIsReadOnly() {
            when(redisTemplate.getExpire("login_fail:" + USER, TimeUnit.SECONDS)).thenReturn(600L);

            assertThat(service.isBlocked(USER)).isFalse();
            assertThat(service.getLockRemainingMinutes(USER)).isEqualTo(10L);

            verify(redisTemplate, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
            verify(valueOps, never()).increment(anyString());
            verify(redisTemplate, never()).delete(anyString());
        }
    }

    @Nested
    @DisplayName("Redis 故障降级：锁定不能因此失效")
    class RedisDown {

        @BeforeEach
        void breakRedis() {
            when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
            when(valueOps.increment(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
            when(redisTemplate.delete(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
        }

        @Test
        @DisplayName("Redis 挂掉后连续 5 次失败仍然锁定（降级计数生效）")
        void localFallbackStillLocksAfterFive() {
            for (int i = 1; i <= 4; i++) {
                assertThat(service.recordFailedAttempt(USER)).isEqualTo(i);
            }
            assertThat(service.isBlocked(USER)).as("4 次时不应锁定").isFalse();

            assertThat(service.recordFailedAttempt(USER)).isEqualTo(5);
            assertThat(service.isBlocked(USER))
                    .as("Redis 不可用时若不降级计数，打掉 Redis 就等于绕过防爆破")
                    .isTrue();
        }

        @Test
        @DisplayName("清除失败时本地计数仍被清掉（否则解锁会失效）")
        void clearWorksLocallyWhenRedisDown() {
            for (int i = 0; i < 5; i++) {
                service.recordFailedAttempt(USER);
            }
            assertThat(service.isBlocked(USER)).isTrue();

            service.clearFailedAttempts(USER);

            assertThat(service.isBlocked(USER))
                    .as("Redis 删除抛异常时本地表也必须清，否则登录成功后立刻又被锁")
                    .isFalse();
        }

        @Test
        @DisplayName("清零后再失败，计数从 1 重新开始（剩余次数回到 4，不残留上次计数）")
        void counterRestartsAfterClear() {
            for (int i = 0; i < 4; i++) {
                service.recordFailedAttempt(USER);
            }

            service.clearFailedAttempts(USER);

            // AuthService 用 5 - 本值算「还可再试 N 次」：这里必须是 1 → 4 次余额
            assertThat(service.recordFailedAttempt(USER)).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("Redis 故障降级：剩余分钟数本地兜底")
    class RedisDownLockRemaining {

        @BeforeEach
        void breakRedis() {
            when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
            when(valueOps.increment(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
            when(redisTemplate.getExpire(anyString(), any(TimeUnit.class)))
                    .thenThrow(new RedisConnectionFailureException("redis down"));
        }

        @Test
        @DisplayName("本地已锁（attempts=5）→ 15 分钟，不会因为读不到 TTL 就报 0")
        void localLockedReportsFullWindow() {
            for (int i = 0; i < 5; i++) {
                service.recordFailedAttempt(USER);
            }
            assertThat(service.isBlocked(USER)).isTrue();

            assertThat(service.getLockRemainingMinutes(USER)).isEqualTo(15L);
        }

        @Test
        @DisplayName("本地未达阈值（attempts=4）→ 0 分钟（与 isBlocked=false 一致）")
        void localUnderThresholdReportsZero() {
            for (int i = 0; i < 4; i++) {
                service.recordFailedAttempt(USER);
            }
            assertThat(service.isBlocked(USER)).isFalse();

            assertThat(service.getLockRemainingMinutes(USER)).isZero();
        }
    }

    @Nested
    @DisplayName("入参防御")
    class InputGuards {

        @Test
        @DisplayName("null / 空白用户名不锁定、不计数（不产生垃圾键）")
        void blankUsernameIsIgnored() {
            assertThat(service.isBlocked(null)).isFalse();
            assertThat(service.isBlocked("   ")).isFalse();
            assertThat(service.recordFailedAttempt(null)).isZero();
            assertThat(service.recordFailedAttempt("")).isZero();

            verify(valueOps, never()).increment(anyString());
        }

        @Test
        @DisplayName("null / 空白用户名查询剩余分钟数返回 0，且不触碰 Redis")
        void blankUsernameHasNoRemainingMinutes() {
            assertThat(service.getLockRemainingMinutes(null)).isZero();
            assertThat(service.getLockRemainingMinutes("  ")).isZero();

            verify(redisTemplate, never()).getExpire(anyString(), any(TimeUnit.class));
        }
    }
}
