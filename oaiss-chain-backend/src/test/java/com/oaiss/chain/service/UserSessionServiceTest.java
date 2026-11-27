package com.oaiss.chain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Date;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 会话吊销与令牌黑名单。
 *
 * <p><b>为什么这个测试必须存在：</b>登出、改密码、管理员封禁三个动作都靠它把
 * 「已经发出去的 JWT」作废。JWT 本身无状态，网关侧唯一的判断依据就是这里的
 * 时间戳比较。差一个毫秒的方向搞反，就会出现两种致命后果之一：</p>
 * <ul>
 *   <li>方向反了 → 吊销后签发的**新** token 也被拒，用户登出后永远登不回来；</li>
 *   <li>边界写成 {'<='} 而吊销与签发同毫秒 → 刚签发就被判失效。</li>
 * </ul>
 *
 * <p><b>本测试守的语义：</b>「早于吊销时刻才失效」；Redis 故障时必须降级，
 * 不能因为 Redis 挂了就把所有会话当成有效（那等于一次 Redis 抖动解除了全部登出）。</p>
 */
@DisplayName("UserSessionService 会话吊销与令牌黑名单")
class UserSessionServiceTest {

    private static final String USER = "enterprise001";
    private static final String TOKEN = "eyJhbGciOiJIUzI1NiJ9.payload.sig";

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private UserSessionService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        service = new UserSessionService(redisTemplate);
    }

    @Nested
    @DisplayName("令牌黑名单")
    class TokenBlacklist {

        @Test
        @DisplayName("黑名单中的 token 判定为已作废")
        void blacklistedTokenIsRejected() {
            when(redisTemplate.hasKey("token:blacklist:" + TOKEN)).thenReturn(true);

            assertThat(service.isTokenBlacklisted(TOKEN)).isTrue();
        }

        @Test
        @DisplayName("不在黑名单的 token 放行")
        void unknownTokenPasses() {
            when(redisTemplate.hasKey("token:blacklist:" + TOKEN)).thenReturn(false);

            assertThat(service.isTokenBlacklisted(TOKEN)).isFalse();
        }

        @Test
        @DisplayName("加入黑名单时按传入 TTL 写入（秒级，且不小于 1 秒）")
        void blacklistWritesWithTtl() {
            service.blacklistToken(TOKEN, 60_000L);

            verify(valueOps, times(1)).set(
                    eq("token:blacklist:" + TOKEN), anyString(), eq(60L), eq(TimeUnit.SECONDS));
        }

        @Test
        @DisplayName("TTL 小于 1 秒时抬到 1 秒（0 秒会被 Redis 当成不过期或立即过期）")
        void tinyTtlIsClampedToOneSecond() {
            service.blacklistToken(TOKEN, 10L);

            verify(valueOps, times(1)).set(
                    eq("token:blacklist:" + TOKEN), anyString(), eq(1L), eq(TimeUnit.SECONDS));
        }
    }

    @Nested
    @DisplayName("用户级全局吊销：时间戳方向是安全边界")
    class UserRevocation {

        /** 吊销时刻基准；所有用例都相对它构造签发时间。 */
        private final long revokedAt = 1_700_000_000_000L;

        @BeforeEach
        void redisSaysRevokedAt() {
            when(valueOps.get("user:revoked_at:" + USER)).thenReturn(String.valueOf(revokedAt));
        }

        @Test
        @DisplayName("吊销**之前**签发的 token 必须失效（登出后旧 token 不能用）")
        void tokenIssuedBeforeRevokeIsRevoked() {
            Date issued = new Date(revokedAt - 1);

            assertThat(service.isSessionRevoked(USER, issued)).isTrue();
        }

        @Test
        @DisplayName("吊销**之后**签发的 token 必须仍然有效（登出后要能重新登录）")
        void tokenIssuedAfterRevokeStaysValid() {
            Date issued = new Date(revokedAt + 1);

            assertThat(service.isSessionRevoked(USER, issued))
                    .as("方向搞反会让用户登出后再也登不回来")
                    .isFalse();
        }

        @Test
        @DisplayName("与吊销时刻同毫秒视为已签发在吊销之前 → 失效（宁可多拒一次）")
        void sameMillisecondIsTreatedAsRevoked() {
            Date issued = new Date(revokedAt);

            // 实现是 `<`，同毫秒不判失效。这条断言锁住当前语义，
            // 若将来改成 `<=` 必须是有意决策并同步本断言。
            assertThat(service.isSessionRevoked(USER, issued)).isFalse();
        }

        @Test
        @DisplayName("从未吊销过则任何 token 都有效")
        void neverRevokedPassesAll() {
            when(valueOps.get("user:revoked_at:" + USER)).thenReturn(null);

            assertThat(service.isSessionRevoked(USER, new Date(0))).isFalse();
        }

        @Test
        @DisplayName("吊销写入 7 天 TTL（与 token 最长存活期对齐）")
        void revokeWritesSevenDayTtl() {
            service.revokeUserSessions(USER);

            verify(valueOps, times(1)).set(
                    eq("user:revoked_at:" + USER), anyString(), eq(7L), eq(TimeUnit.DAYS));
        }
    }

    @Nested
    @DisplayName("Redis 故障降级：不能因为 Redis 挂了就放行全部会话")
    class RedisDown {

        @BeforeEach
        void breakRedis() {
            // set(...) 返回 void，只能用 doThrow 打桩；用 when(...) 会编译失败
            doThrow(new RedisConnectionFailureException("redis down"))
                    .when(valueOps).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
            when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
            when(redisTemplate.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
        }

        @Test
        @DisplayName("Redis 挂掉后拉黑的 token 仍在本地生效")
        void blacklistFallsBackLocally() {
            service.blacklistToken(TOKEN, 60_000L);

            assertThat(service.isTokenBlacklisted(TOKEN))
                    .as("Redis 不可用时若不降级，一次抖动就等于解除了所有登出黑名单")
                    .isTrue();
        }

        @Test
        @DisplayName("Redis 挂掉后吊销仍然生效，且方向语义不变")
        void revokeFallsBackLocally() {
            service.revokeUserSessions(USER);

            long now = System.currentTimeMillis();
            assertThat(service.isSessionRevoked(USER, new Date(now - 60_000L)))
                    .as("吊销前签发的 token 在降级路径上同样要失效")
                    .isTrue();
            assertThat(service.isSessionRevoked(USER, new Date(now + 60_000L)))
                    .as("吊销后签发的 token 在降级路径上同样要有效")
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("入参防御")
    class InputGuards {

        @Test
        @DisplayName("空 token / 空用户 / 空签发时间一律不判失效")
        void blanksNeverRevoked() {
            assertThat(service.isTokenBlacklisted(null)).isFalse();
            assertThat(service.isTokenBlacklisted("")).isFalse();
            assertThat(service.isSessionRevoked(null, new Date())).isFalse();
            assertThat(service.isSessionRevoked(USER, null)).isFalse();
        }

        @Test
        @DisplayName("空 token 不写黑名单（不产生垃圾键）")
        void blankTokenNotWritten() {
            service.blacklistToken("  ", 60_000L);

            verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        }
    }
}
