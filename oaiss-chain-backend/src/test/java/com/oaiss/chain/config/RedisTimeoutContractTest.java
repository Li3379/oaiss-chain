package com.oaiss.chain.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G-16-X2 回归锁：Redis 不可用时验证码接口必须快速失败。
 *
 * <p>Phase 16 UAT 实测：Docker Desktop 崩溃导致 Redis 断连期间，
 * {@code GET /api/v1/captcha/generate} 连续 3 次 8s+ 无响应。
 * 根因是 {@code spring.data.redis.timeout} 取 10s（命令读超时）且
 * {@code connect-timeout} 未显式配置（Lettuce 默认同为 10s）；一次验证码请求
 * 含 {@code @RateLimit} Lua 与业务 SET 两次往返，叠加后远超 8s。
 *
 * <p>同时移除了一段从未生效的 {@code lettuce.pool} 配置——pom 未引入
 * {@code commons-pool2}，Boot 会静默忽略该段，留着会让人误以为存在池保护。
 */
class RedisTimeoutContractTest {

    /** 建连与命令往返的上限。2s 是本项目对 Redis 故障的容忍窗口。 */
    private static final long MAX_TIMEOUT_MS = 3000;

    private static final Pattern DEFAULT_MS =
            Pattern.compile("\\$\\{[A-Z_]+:(\\d+)}");

    @Test
    @DisplayName("application.yml 的 Redis 超时必须显式配置且不超过 3s")
    void devProfileBoundsRedisTimeouts() {
        assertBoundedTimeout("application.yml", "spring.data.redis.connect-timeout");
        assertBoundedTimeout("application.yml", "spring.data.redis.timeout");
    }

    @Test
    @DisplayName("application-prod.yml 的 Redis 超时必须显式配置且不超过 3s")
    void prodProfileBoundsRedisTimeouts() {
        assertBoundedTimeout("application-prod.yml", "spring.data.redis.connect-timeout");
        assertBoundedTimeout("application-prod.yml", "spring.data.redis.timeout");
    }

    @Test
    @DisplayName("不得遗留从未生效的 lettuce.pool 配置")
    void noDeadPoolConfiguration() {
        assertThat(loadYaml("application.yml").getProperty("spring.data.redis.lettuce.pool.max-active"))
                .as("pom 未引入 commons-pool2 时该段被 Boot 静默忽略，会伪装成「已有池保护」")
                .isNull();
    }

    private void assertBoundedTimeout(String resourceName, String key) {
        String raw = loadYaml(resourceName).getProperty(key);
        assertThat(raw)
                .as("%s 缺少 %s：不显式配置时 Lettuce 默认 10s，"
                        + "一次验证码请求两次往返会被拖到 8s 以上", resourceName, key)
                .isNotNull();

        Matcher matcher = DEFAULT_MS.matcher(raw);
        assertThat(matcher.find())
                .as("%s 的 %s 必须写成 ${ENV_VAR:默认值} 形式，实际为 %s", resourceName, key, raw)
                .isTrue();

        long defaultMs = Long.parseLong(matcher.group(1));
        assertThat(defaultMs)
                .as("%s 的 %s 默认值 %dms 过宽，Redis 故障时请求线程会被长时间占用",
                        resourceName, key, defaultMs)
                .isLessThanOrEqualTo(MAX_TIMEOUT_MS);
    }

    private Properties loadYaml(String resourceName) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(resourceName));
        Properties properties = yaml.getObject();
        assertThat(properties).isNotNull();
        return properties;
    }
}