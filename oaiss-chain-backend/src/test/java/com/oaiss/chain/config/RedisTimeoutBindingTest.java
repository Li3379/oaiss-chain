package com.oaiss.chain.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G-16-X2 第二道锁：配置项的「名字」必须被 Spring Boot 真正绑定。
 *
 * <p>{@link RedisTimeoutContractTest} 只断言 yml 里写了什么；本类进一步用
 * Boot 自己的 {@link Binder} 把 {@code application.yml} 绑到
 * {@link RedisProperties}，证明键名拼写正确、Duration 解析成功。
 *
 * <p>这条必要的原因是：本次事故的另一半正是「键名对不上 ⇒ Boot 静默忽略」——
 * 原来的 {@code lettuce.pool} 段就因此从未生效。只读文本比对挡不住同类问题。
 */
class RedisTimeoutBindingTest {

    private static final long MAX_TIMEOUT_MS = 3000;

    @Test
    @DisplayName("application.yml 的 Redis 超时能被 Boot 绑定到 RedisProperties")
    void devProfileBindsTimeout() {
        RedisProperties props = bindRedisProperties("application.yml");

        assertThat(props.getConnectTimeout())
                .as("connect-timeout 未绑定：Lettuce 会退回默认 10s，故障时长期阻塞")
                .isNotNull();
        assertThat(props.getTimeout())
                .as("timeout 未绑定：命令往返会退回默认 10s")
                .isNotNull();

        assertThat(props.getConnectTimeout().toMillis()).isLessThanOrEqualTo(MAX_TIMEOUT_MS);
        assertThat(props.getTimeout().toMillis()).isLessThanOrEqualTo(MAX_TIMEOUT_MS);
    }

    @Test
    @DisplayName("application-prod.yml 的 Redis 超时能被 Boot 绑定到 RedisProperties")
    void prodProfileBindsTimeout() {
        RedisProperties props = bindRedisProperties("application-prod.yml");

        assertThat(props.getConnectTimeout()).isNotNull();
        assertThat(props.getTimeout()).isNotNull();
        assertThat(props.getConnectTimeout().toMillis()).isLessThanOrEqualTo(MAX_TIMEOUT_MS);
        assertThat(props.getTimeout().toMillis()).isLessThanOrEqualTo(MAX_TIMEOUT_MS);
        assertThat(props.getTimeout()).isEqualTo(Duration.ofMillis(2000));
    }

    private RedisProperties bindRedisProperties(String resourceName) {
        List<PropertySource<?>> sources;
        try {
            sources = new YamlPropertySourceLoader().load(resourceName, new ClassPathResource(resourceName));
        } catch (Exception e) {
            throw new IllegalStateException("无法加载 " + resourceName, e);
        }
        assertThat(sources).isNotEmpty();

        // Boot 绑定时先用 Environment 解析 ${ENV:default} 占位符，再转 Duration。
        // 少了这一层，Binder 会把整串 "${REDIS_TIMEOUT_MS:2000}" 当字面量去转，
        // 报 "is not a valid duration"——那是测试脚手架的问题，不是配置的问题。
        StandardEnvironment environment = new StandardEnvironment();
        sources.forEach(environment.getPropertySources()::addLast);

        return new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(environment))
                .bind("spring.data.redis", RedisProperties.class)
                .orElseThrow(() -> new AssertionError(resourceName + " 中无法绑定 spring.data.redis"));
    }
}