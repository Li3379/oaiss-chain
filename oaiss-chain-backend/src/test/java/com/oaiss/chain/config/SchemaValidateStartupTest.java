package com.oaiss.chain.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code spring.jpa.hibernate.ddl-auto} 守卫（T-18-25 的唯一缓解手段）。
 *
 * <p><b>为什么必须有这个测试：</b>Phase 18 全部工作的目标只有一个——让应用在
 * Phase 17 的 30 表基线上以 {@code ddl-auto: validate} 启动。把该键改回
 * {@code none} 或 {@code update} 能让启动「通过」，而实体与表依旧不一致：
 * Hibernate 不再逐列比对，{@code Certificate} 缺失、余额列残留、类型不匹配
 * 全部静默通过。那会让 18-01～18-05 的全部工作变成<b>假绿</b>，且没有任何
 * 现有测试会红——因为测试 profile 用的是 H2 + {@code create-drop}，根本不读
 * 这个键的生产语义。
 *
 * <p>所以本类把「绕过路径」本身变成红灯：谁把生产 profile 的 ddl-auto 改成
 * 非 validate，谁就在这里失败。
 *
 * <p><b>为什么不连真实 MySQL：</b>{@code validate} 的实际比对需要真实 schema，
 * 而测试 profile 是 H2 + {@code create-drop}——在测试里起 Spring 上下文测到的是
 * H2 自建的 schema，不是 V1。真正的启动验证由
 * {@code scripts/db/smoke-validate-startup.sh} 完成（D-18-04 判据 1）。
 * 本类只做配置层断言：纯 JUnit，不起容器。
 *
 * <p><b>断言方向的实测依据（勿凭想象改）：</b>
 * <ul>
 *   <li>{@code application.yml} / {@code -dev} / {@code -docker} / {@code -prod}
 *       四份<strong>显式声明</strong> {@code validate} → 断言值等于 validate；</li>
 *   <li>{@code application-local.yml} / {@code -fabric} 全文<strong>没有</strong>
 *       {@code jpa:} 块、没有 {@code ddl-auto} 键 → 它们继承 {@code application.yml}
 *       的 validate。断言必须是「不含该键」而不是「含 validate」——后者会立刻失败。
 *       「不含该键」恰好就是「谁都没改过它」的证明：若将来有人在 local 里写了
 *       {@code none}，这条断言立刻红。</li>
 *   <li>{@code application-test.yml} 是 {@code create-drop}（测试专用，非生产路径）
 *       → 显式排除，不加断言。给它加 validate 断言会打断全量单测。</li>
 * </ul>
 *
 * @author OAISS Team
 */
class SchemaValidateStartupTest {

    private static final String DDL_AUTO_KEY = "spring.jpa.hibernate.ddl-auto";

    /**
     * 显式声明 ddl-auto 的四份 profile —— 每一份都必须是 {@code validate}。
     *
     * <p>新增 profile 若也声明该键，应加进这个数组；不声明则走
     * {@link #profilesWithoutDdlAutoInheritTheBaseValidate()} 的那条路径。
     */
    @Test
    void profilesDeclaringDdlAutoMustValidate() {
        String[] declaringProfiles = {
                "application.yml",
                "application-dev.yml",
                "application-docker.yml",
                "application-prod.yml",
        };

        for (String resource : declaringProfiles) {
            Properties properties = loadYaml(resource);

            assertThat(properties.getProperty(DDL_AUTO_KEY))
                    .as("%s 必须显式声明 ddl-auto=validate；改成 none/update 会让 Phase 18 "
                            + "的全部实体-表对齐工作变成假绿（启动通过但不再逐列比对）", resource)
                    .isEqualTo("validate");
        }
    }

    /**
     * 未声明该键的 profile 必须<strong>持续</strong>不声明 —— 它们靠继承
     * {@code application.yml} 的 validate。
     *
     * <p>这里断言的是 {@code isNull()} 而不是「值等于 validate」：一旦有人在
     * local 里写下 {@code ddl-auto: none}（本地调试时很诱人的一行），
     * 该属性就从 null 变成 "none"，本断言立刻红。这是「无人改过」的机器证明。
     */
    @Test
    void profilesWithoutDdlAutoInheritTheBaseValidate() {
        String[] inheritingProfiles = {
                "application-local.yml",
                "application-fabric.yml",
        };

        for (String resource : inheritingProfiles) {
            Properties properties = loadYaml(resource);

            assertThat(properties)
                    .as("读不到 %s", resource)
                    .isNotNull();

            assertThat(properties.getProperty(DDL_AUTO_KEY))
                    .as("%s 不得写入 ddl-auto —— 它继承 application.yml 的 validate。"
                            + "该键一旦出现（哪怕是 none），就会覆盖主配置，让真实启动绕过逐列校验", resource)
                    .isNull();
        }
    }

    /**
     * 测试 profile 是唯一允许偏离的：{@code create-drop} 用于 H2 自建 schema。
     *
     * <p>这条断言不是「允许随便写」，而是把既有事实钉住，防止有人误把
     * test profile 的 create-drop 一起改成 validate（那会让全量单测因为
     * H2 上没有 V1 的表而全红）。
     */
    @Test
    void testProfileKeepsCreateDropForH2() {
        Properties properties = loadYaml("application-test.yml");

        assertThat(properties.getProperty(DDL_AUTO_KEY))
                .as("test profile 用 H2 + create-drop 自建 schema；改成 validate 会让全量单测红")
                .isEqualTo("create-drop");
    }

    /**
     * 用与 {@link FlywayBaselineContractTest} 相同的方式读 YAML —— 同一个包里
     * 两套读法会让人以为有语义差异，实际没有。
     */
    private Properties loadYaml(String resourceName) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(resourceName));
        return yaml.getObject();
    }
}
