package com.oaiss.chain.aop;

import com.oaiss.chain.annotation.RateLimit;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.controller.EnterpriseInferenceController;
import com.oaiss.chain.controller.NotificationController;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.security.JwtUserDetails;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 回归测试：企业推断与通知已读的限流必须按用户隔离。
 *
 * <p><b>缺陷（2026-12-01 报告）：</b>{@code EnterpriseInferenceController#inferEnterprise}
 * 的 {@code @RateLimit(key = "enterprise-inference", limit = 10, period = 60)} 未写
 * {@code limitType}，取默认值 {@link RateLimit.LimitType#DEFAULT}。
 * {@link RateLimitAspect} 的 {@code default} 分支把 key 拼成
 * {@code rate_limit:enterprise-inference:global}——既不含 userId 也不含 IP。
 * 结果：预置该 key 为 10 后，本会话第一次请求（ADMIN）也直接 400/1010；
 * 两个用户在同一分钟内会互相耗尽对方的配额。</p>
 *
 * <p><b>同族问题：</b>{@code NotificationController#markAsRead}（30/60s）与
 * {@code #markAllAsRead}（10/60s）同样是全局限流，而这两个操作语义是
 * 「用户标记<b>自己的</b>通知已读」——全局 key 会让两个用户在同一窗口互相拒。</p>
 *
 * <p><b>本测试为什么是根因而非现象：</b>它不 mock 掉 {@code buildRateLimitKey} 的
 * limitType 分支，而是把<b>真实控制器方法</b>上的注解交给<b>真实切面</b>，
 * 用一个「按 key 独立计数的假 Redis」代替 Lua 的 INCR。断言链是
 * 注解事实（USER + 配额）→ 两个用户在同一窗口各用满自己的配额互不影响
 * → 拼出的 key 形如 {@code ...:user:<id>} 且不出现 {@code :global}。
 * 任何一步回退成全局 key，用户 B 的首个请求就会撞到用户 A 耗尽的计数器而被拒——测试转红。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("限流粒度回归：用户维度隔离（企业推断 / 通知已读）")
class UserScopedRateLimitRegressionTest {

    private static final long USER_A = 1001L;
    private static final long USER_B = 1002L;

    /** 企业推断的配额必须与同族 AI 端点一致：CopilotController 的 policy-qa /
     *  report-analysis / procurement-advice 均为 20 次/60 秒、limitType = USER
     *  （CopilotController.java:69、:89、:169）。 */
    private static final int AI_FAMILY_LIMIT = 20;
    private static final int WINDOW_SECONDS = 60;

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 三个端点的注解事实。
     *
     * <p>企业推断的配额对齐同族 AI 端点 20 次/60 秒；通知两个端点维持既有配额，
     * 只要求改成按用户。配额一并钉死，避免「改成 USER 时顺手改了数字」漏检。</p>
     */
    static Stream<Arguments> userScopedEndpoints() throws NoSuchMethodException {
        return Stream.of(
                Arguments.of("企业推断", EnterpriseInferenceController.class.getMethod(
                                "inferEnterprise", Long.class, JwtUserDetails.class),
                        AI_FAMILY_LIMIT),
                Arguments.of("标记单条通知已读", NotificationController.class.getMethod(
                                "markAsRead", JwtUserDetails.class, Long.class),
                        30),
                Arguments.of("一键标记全部通知已读", NotificationController.class.getMethod(
                                "markAllAsRead", JwtUserDetails.class),
                        10)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userScopedEndpoints")
    @DisplayName("注解必须声明 LimitType.USER，窗口 60 秒，配额符合约定")
    void endpointMustDeclareUserScopedRateLimit(String label, Method method, int expectedLimit) {
        RateLimit annotation = method.getAnnotation(RateLimit.class);

        assertThat(annotation)
                .as("%s 必须带 @RateLimit", label)
                .isNotNull();
        assertThat(annotation.limitType())
                .as("%s 必须按用户限流；默认 DEFAULT 会拼成 rate_limit:<key>:global，"
                        + "两个用户在同一分钟内互相拒", label)
                .isEqualTo(RateLimit.LimitType.USER);
        assertThat(annotation.period())
                .as("%s 的窗口", label)
                .isEqualTo(WINDOW_SECONDS);
        assertThat(annotation.limit())
                .as("%s 的配额", label)
                .isEqualTo(expectedLimit);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("userScopedEndpoints")
    @DisplayName("两个不同用户在同一窗口内各用满自己的配额，互不影响")
    void twoUsersExhaustOwnQuotaIndependently(String label, Method method, int expectedLimit)
            throws Throwable {
        CountingRedisScriptTemplate fakeRedis = new CountingRedisScriptTemplate();
        RateLimitAspect aspect = new RateLimitAspect(redisTemplate, fakeRedis);
        ProceedingJoinPoint joinPoint = joinPointFor(method);

        // ---- 用户 A：用满自己的配额 ----
        authenticateAs(USER_A);
        for (int i = 1; i <= expectedLimit; i++) {
            assertThat(aspect.enforceRateLimit(joinPoint))
                    .as("%s：用户 A 第 %d 次请求（自己的配额 %d）", label, i, expectedLimit)
                    .isEqualTo("ok");
        }
        // 第 limit + 1 次被拒——先证明 A 的配额确实用满，否则下一条断言证明不了隔离
        assertThatThrownBy(() -> aspect.enforceRateLimit(joinPoint))
                .as("%s：用户 A 超出自己的配额必须 1010", label)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getCode())
                .isEqualTo(ErrorCode.REQUEST_TOO_FREQUENT);

        // ---- 用户 B：同一窗口（同一张计数表）里首次请求必须放行 ----
        authenticateAs(USER_B);
        for (int i = 1; i <= expectedLimit; i++) {
            assertThat(aspect.enforceRateLimit(joinPoint))
                    .as("%s：用户 B 第 %d 次请求——用户 A 已用尽配额，B 仍应用自己的配额；"
                            + "此处若被拒，说明 key 是全局的（缺陷本体）", label, i)
                    .isEqualTo("ok");
        }
        assertThatThrownBy(() -> aspect.enforceRateLimit(joinPoint))
                .as("%s：用户 B 用尽自己的配额后同样 1010", label)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getCode())
                .isEqualTo(ErrorCode.REQUEST_TOO_FREQUENT);

        // ---- key 形状：必须是 ...:user:<id>，且不得出现 global ----
        List<String> keys = fakeRedis.capturedKeys();
        assertThat(keys).as("%s 至少发生过一次 Redis INCR", label).isNotEmpty();
        assertThat(keys).as("%s 的限流 key 不得落到全局桶", label)
                .noneMatch(k -> k.endsWith(":global"));
        assertThat(keys).as("%s 的限流 key 必须携带用户 A 的 userId", label)
                .anyMatch(k -> k.endsWith(":user:" + USER_A));
        assertThat(keys).as("%s 的限流 key 必须携带用户 B 的 userId", label)
                .anyMatch(k -> k.endsWith(":user:" + USER_B));
    }

    // ------------------------------------------------------------------
    // 测试替身
    // ------------------------------------------------------------------

    /**
     * 假 Redis：按 key 独立计数，等价于 {@code RateLimitAspect} 里 Lua 脚本的
     * {@code INCR} 语义（不设过期 ≈ 「同一个 60 秒窗口内」）。
     *
     * <p>刻意不按用户去重、也不读注解里的 limit——超限判定留给被测切面自己做
     * （{@code currentCount > annotation.limit()}）。这样「切面把两个用户混进
     * 一个桶」会直接表现为用户 B 被拒，而不是被替身掩盖。</p>
     */
    private static final class CountingRedisScriptTemplate extends RedisTemplate<String, Long> {

        private final Map<String, AtomicInteger> counters = new ConcurrentHashMap<>();
        private final List<String> keysSeen = Collections.synchronizedList(new ArrayList<>());

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            String key = keys.get(0);
            keysSeen.add(key);
            long count = counters.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
            return (T) Long.valueOf(count);
        }

        List<String> capturedKeys() {
            synchronized (keysSeen) {
                return List.copyOf(keysSeen);
            }
        }
    }

    private ProceedingJoinPoint joinPointFor(Method method) throws Throwable {
        ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
        MethodSignature signature = mock(MethodSignature.class);
        when(joinPoint.getSignature()).thenReturn(signature);
        when(signature.getMethod()).thenReturn(method);
        when(joinPoint.proceed()).thenReturn("ok");
        return joinPoint;
    }

    /** 装入真实 {@code JwtUserDetails}：切面按 principal 的 userId 取限流维度。 */
    private void authenticateAs(long userId) {
        JwtUserDetails principal = JwtUserDetails.builder()
                .userId(userId)
                .username("user" + userId)
                .userType(4)
                .roles(List.of("THIRD_PARTY"))
                .enabled(true)
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        principal.getAuthorities()));
    }
}
