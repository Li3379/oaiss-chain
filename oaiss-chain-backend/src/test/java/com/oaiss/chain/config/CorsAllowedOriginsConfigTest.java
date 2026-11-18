package com.oaiss.chain.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.util.Arrays;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class CorsAllowedOriginsConfigTest {

    @Test
    void baseConfigAllowsLocal127Frontend() {
        assertAllowedOrigin("application.yml", "http://127.0.0.1:5173");
    }

    @Test
    void baseConfigAllowsAlternateLocalFrontendPort() {
        assertAllowedOrigin("application.yml", "http://127.0.0.1:5174");
    }

    @Test
    void devConfigAllowsLocal127Frontend() {
        assertAllowedOrigin("application-dev.yml", "http://127.0.0.1:5173");
    }

    @Test
    void devConfigAllowsAlternateLocalFrontendPort() {
        assertAllowedOrigin("application-dev.yml", "http://127.0.0.1:5174");
    }

    // ==================== 端口漂移守卫（2026-11-18）====================
    //
    // Vite 在 5173 被占用时会自动跳到 5175、5176……精确白名单兜不住，
    // 整个前端登录被 CORS 拒成 403 而报错信息指向"无权限"。
    // local/dev 改用 Origin 模式白名单，prod 必须保持精确枚举。

    @Test
    void localConfigUsesOriginPatternsForPortDrift() {
        Properties properties = loadYaml("application-local.yml");
        String patterns = properties.getProperty("app.cors.allowed-origin-patterns");

        assertThat(patterns)
                .as("application-local.yml 必须用模式白名单，否则 Vite 换端口即 403")
                .isNotNull()
                .contains("http://localhost:*")
                .contains("http://127.0.0.1:*");
    }

    @Test
    void prodConfigDoesNotUseOriginPatterns() {
        Properties properties = loadYaml("application-prod.yml");

        assertThat(properties.getProperty("app.cors.allowed-origin-patterns"))
                .as("生产环境不得启用通配模式，必须走 CORS_ALLOWED_ORIGINS 精确枚举")
                .isNull();
    }

    @Test
    void prodConfigStillUsesExplicitOrigins() {
        Properties properties = loadYaml("application-prod.yml");

        assertThat(properties.getProperty("app.cors.allowed-origins"))
                .as("生产环境必须保留显式来源白名单")
                .isNotNull();
    }

    private Properties loadYaml(String resourceName) {
        // 用 main 源文件绝对路径读取：src/test/resources/application.yml 为 @WebMvcTest
        // ratelimit 覆盖件（有意遮蔽同名 main 文件），classpath 读取会命中错误目标
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/" + resourceName));
        Properties properties = yaml.getObject();
        assertThat(properties).isNotNull();
        return properties;
    }

    private void assertAllowedOrigin(String resourceName, String expectedOrigin) {
        Properties properties = loadYaml(resourceName);
        String originsValue = properties.getProperty("app.cors.allowed-origins");
        assertThat(originsValue)
                .as("%s should include %s", resourceName, expectedOrigin)
                .isNotNull();

        // The value may contain Spring env var placeholders like ${VAR:default}
        // Just check that the expected origin appears somewhere in the value
        assertThat(originsValue).contains(expectedOrigin);
    }
}
