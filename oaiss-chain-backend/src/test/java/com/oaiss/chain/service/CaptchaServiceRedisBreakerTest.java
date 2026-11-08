package com.oaiss.chain.service;

import com.oaiss.chain.dto.CaptchaResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * G-16-X2：Redis 故障时验证码服务必须快速降级，而不是每次请求都等满超时。
 *
 * <p>UAT 实测背景：Docker Desktop 崩溃导致 Redis 断连期间，
 * {@code GET /api/v1/captcha/generate} 连续 3 次 8s+ 无响应。
 * 把超时从 10s 降到 2s 后，黑洞场景（TCP 可连但不回包）仍然要 4～6.6s——
 * 因为一次请求含 {@code @RateLimit} 与业务 SET 两次往返，各自计满超时。
 *
 * <p>所以除了配置超时，服务层还需要熔断：Redis 失败一次后，
 * 在窗口期内直接走本地存储，不再付超时代价。
 */
class CaptchaServiceRedisBreakerTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private CaptchaService captchaService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        captchaService = new CaptchaService(redisTemplate);
    }

    @Test
    @DisplayName("Redis 抛错后应降级到本地存储，验证码仍可使用")
    void fallsBackToLocalStoreWhenRedisFails() {
        org.mockito.Mockito.doThrow(new RuntimeException("Redis connection refused"))
                .when(valueOps).set(anyString(), anyString(), anyLong(), eq(TimeUnit.SECONDS));

        CaptchaResponse response = captchaService.generateCaptcha();

        // SET 失败被吞掉并落本地，接口本身不抛异常
        assertThat(response.getCaptchaKey()).isNotBlank();
        // 本地存储生效：key 可被查到（错误码而非 NOT_FOUND）
        assertThat(captchaService.verifyCaptchaDetailed(response.getCaptchaKey(), "XXXX"))
                .isEqualTo(CaptchaVerifyResult.WRONG_CODE);
    }

    @Test
    @DisplayName("Redis 失败一次后，后续生成不应再访问 Redis（熔断生效）")
    void skipsRedisDuringBreakerWindow() {
        org.mockito.Mockito.doThrow(new RuntimeException("Redis timeout"))
                .when(valueOps).set(anyString(), anyString(), anyLong(), eq(TimeUnit.SECONDS));

        captchaService.generateCaptcha();   // 第一次：触碰 Redis，失败
        captchaService.generateCaptcha();   // 第二次：熔断窗口内
        captchaService.generateCaptcha();   // 第三次：同上

        // 只应发生过一次真实调用——这正是把「每次都等超时」压成「每窗口一次」的关键
        verify(valueOps, times(1)).set(anyString(), anyString(), anyLong(), eq(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("熔断后不应再读 Redis，验证走本地存储")
    void verifyDoesNotTouchRedisDuringBreakerWindow() {
        // 写入先失败，把服务打进熔断态
        org.mockito.Mockito.doThrow(new RuntimeException("Redis down"))
                .when(valueOps).set(anyString(), anyString(), anyLong(), eq(TimeUnit.SECONDS));
        CaptchaResponse response = captchaService.generateCaptcha();

        org.mockito.Mockito.clearInvocations(valueOps);
        captchaService.verifyCaptchaDetailed(response.getCaptchaKey(), "XXXX");

        verify(valueOps, never()).get(anyString());
    }

    @Test
    @DisplayName("Redis 健康时不应走本地存储，验证码写入 Redis")
    void usesRedisWhenHealthy() {
        CaptchaResponse response = captchaService.generateCaptcha();

        verify(valueOps).set(eq("captcha:" + response.getCaptchaKey()), anyString(),
                eq(300L), eq(TimeUnit.SECONDS));
    }
}