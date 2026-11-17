package com.oaiss.chain.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class ProductionProfileContractTest {

    @Test
    void productionProfileDisablesSwaggerAndOpenApi() {
        Properties properties = loadYaml("application-prod.yml");

        assertThat(properties.getProperty("springdoc.api-docs.enabled")).isEqualTo("false");
        assertThat(properties.getProperty("springdoc.swagger-ui.enabled")).isEqualTo("false");
    }

    @Test
    void productionProfileUsesStrictPersistenceSettings() {
        Properties properties = loadYaml("application-prod.yml");

        assertThat(properties.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
        assertThat(properties.getProperty("spring.flyway.enabled")).isEqualTo("true");
        // validate-on-migrate 管漂移：prod 上 checksum 不符必须启动失败，而不是 up to date。
        assertThat(properties.getProperty("spring.flyway.validate-on-migrate")).isEqualTo("true");
        // baseline-on-migrate=false 管真空库：非空库上 Flyway 必须硬失败，这是重建基线后的护栏。
        assertThat(properties.getProperty("spring.flyway.baseline-on-migrate")).isEqualTo("false");
        // repair-on-migrate 是幽灵键：Spring Boot 的 Flyway 配置元数据里不存在该属性，
        // 绑定时被静默忽略，从未生效。断言它「为 null」才能证明它已被真正删除；
        // 若改成 isEqualTo("false")，有人在配置里写回 false 时测试依然会绿，保护为零。
        assertThat(properties.getProperty("spring.flyway.repair-on-migrate")).isNull();
    }

    @Test
    void productionProfileExposesExpectedActuatorEndpoints() {
        Properties properties = loadYaml("application-prod.yml");

        assertThat(properties.getProperty("management.endpoints.web.exposure.include"))
                .isEqualTo("health,info,prometheus");
        assertThat(properties.getProperty("management.endpoint.health.probes.enabled"))
                .isEqualTo("true");
    }

    @Test
    void productionProfileRequiresExplicitInfrastructureBindings() {
        Properties properties = loadYaml("application-prod.yml");

        assertThat(properties.getProperty("spring.datasource.url")).isEqualTo("${DB_URL}");
        assertThat(properties.getProperty("spring.datasource.username")).isEqualTo("${DB_USERNAME}");
        assertThat(properties.getProperty("spring.datasource.password")).isEqualTo("${DB_PASSWORD}");
        assertThat(properties.getProperty("ml.service.secret")).isEqualTo("${ML_SERVICE_SECRET:}");
        assertThat(properties.getProperty("app.cors.allowed-origins")).isEqualTo("${CORS_ALLOWED_ORIGINS}");
    }

    private Properties loadYaml(String resourceName) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(resourceName));
        Properties properties = yaml.getObject();
        assertThat(properties).isNotNull();
        return properties;
    }
}
