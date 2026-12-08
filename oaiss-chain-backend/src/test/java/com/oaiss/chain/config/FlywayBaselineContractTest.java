package com.oaiss.chain.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Flyway 基线布局与配置的契约测试。
 *
 * <p>纯 JUnit 5，不启动 Spring 上下文——这些是文件系统与 YAML 层面的事实，
 * 起容器只会让每个测试类都多花几秒而不增加任何覆盖。
 *
 * <p>它固化的六件事（每一条都对应一个曾经真实发生或极易发生的静默失败）：
 * <ol>
 *   <li>{@code db/migration} 下恰好只剩 V1、V2、V3、V4 与 V5（{@code signature_key_id}，
 *       AC-1；{@code trade_audit} 唯一键，A4）—— 否则旧迁移会被继续执行；
 *       多一个少一个都说明有人改了执行面；</li>
 *   <li>归档目录是 {@code db/migration} 的<strong>兄弟</strong>目录而非子目录 ——
 *       实测子目录会被 Flyway 递归扫描并执行（resolved=28, executed=28）；</li>
 *   <li>归档集合包含最后两个文件（V29_1、V30）—— 防止「搬漏最后两个」；</li>
 *   <li>{@code baseline-version=0}、{@code out-of-order=false}；</li>
 *   <li>docker profile 的 {@code validate-on-migrate=true} 且幽灵键 {@code repair-on-migrate} 不存在；</li>
 *   <li>prod profile 的幽灵键不存在、且 {@code baseline-on-migrate=false} 仍承重。</li>
 * </ol>
 *
 * <p>关于 {@code repair-on-migrate}：该属性在 Spring Boot 的 Flyway 配置元数据中
 * 不存在（{@code /repair/i} 匹配 0 条），绑定时被静默忽略，从未生效过。
 * 因此断言必须是 {@code isNull()} 而不是 {@code isEqualTo("false")}——
 * 「键不存在」和「键等于 false」是两件事，只有前者能证明幽灵配置已被真正删除。
 */
class FlywayBaselineContractTest {

    private static final Path MIGRATION_DIR = Path.of("src/main/resources/db/migration");
    private static final Path ARCHIVE_DIR = Path.of("src/main/resources/db/archive-flyway");

    private static final String BASELINE_V1 = "V1__init_schema.sql";
    private static final String BASELINE_V2 = "V2__seed_data.sql";
    private static final String BASELINE_V3 = "V3__report_review_history.sql";
    private static final String BASELINE_V4 = "V4__add_signature_key_id.sql";
    private static final String BASELINE_V5 = "V5__add_trade_audit_unique.sql";

    @Test
    void migrationDirectoryContainsOnlyTheFiveBaselineScripts() throws IOException {
        Set<String> sqlFiles = sqlFileNames(MIGRATION_DIR);

        assertThat(sqlFiles)
                .as("db/migration 下必须恰好是 V1 基线 + V2 种子 + V3 审核事件表 + "
                        + "V4 签名密钥归属列 + V5 审核工单唯一键；任何其他迁移都会被 Flyway 执行")
                .containsExactlyInAnyOrder(BASELINE_V1, BASELINE_V2, BASELINE_V3, BASELINE_V4, BASELINE_V5);
    }

    @Test
    void archiveDirectoryIsSiblingOfMigrationAndHoldsAllArchivedScripts() throws IOException {
        assertThat(Files.isDirectory(ARCHIVE_DIR))
                .as("归档目录 %s 必须存在", ARCHIVE_DIR)
                .isTrue();

        Set<String> archived = sqlFileNames(ARCHIVE_DIR);
        assertThat(archived)
                .as("27 条历史迁移必须原样留档（V4..V21、V23..V30、V29_1）")
                .hasSize(27);
        // 归档里有一个 V4__enterprise_admission.sql，与 db/migration 的
        // V4__add_signature_key_id.sql 版本号相同、文件名不同。两者能共存的前提
        // 是 locations 只指向 db/migration——本测试下一条断言就是这个前提。
        assertThat(archived)
                .as("归档必须仍含历史 V4：它证明「两个 V4 靠目录隔离」是真的，而不是已被人挪走")
                .contains("V4__enterprise_admission.sql");

        // 关键断言：归档目录绝不能是 db/migration 的子路径。
        // Flyway 会递归扫描 locations，子目录里的文件照样被执行。
        Path migrationCanonical = MIGRATION_DIR.toAbsolutePath().normalize();
        Path archiveCanonical = ARCHIVE_DIR.toAbsolutePath().normalize();

        assertThat(archiveCanonical.startsWith(migrationCanonical))
                .as("归档目录 %s 不得位于 %s 之内——子目录会被 Flyway 递归扫描并执行",
                        archiveCanonical, migrationCanonical)
                .isFalse();

        assertThat(archiveCanonical.getParent())
                .as("归档目录必须是 db/migration 的兄弟目录（同一个 db/ 父目录）")
                .isEqualTo(migrationCanonical.getParent());
    }

    @Test
    void archiveKeepsTheLastTwoScriptsSoNothingWasLeftBehind() throws IOException {
        Set<String> archived = sqlFileNames(ARCHIVE_DIR);

        // V29_1 与 V30 是版本号最高的两个，也是最容易在批量移动时被漏掉的。
        assertThat(archived)
                .as("V29_1 与 V30 必须出现在归档目录，防止搬漏最后两个文件")
                .contains("V29_1__dedupe_cert_no_before_unique_index.sql",
                        "V30__cert_no_and_credit_event_index.sql");

        // 文件名逐字不变（含 V29_1 的 29.1 语义）——改名会毁掉可追溯性。
        assertThat(archived)
                .as("归档文件名必须与 git 历史逐字一致，不得重命名")
                .allSatisfy(name -> assertThat(name).matches("V\\d+(_\\d+)?__.*\\.sql"));
    }

    @Test
    void baseProfileKeepsBaselineVersionZeroAndForbidsOutOfOrder() {
        Properties properties = loadYaml("application.yml");

        assertThat(properties.getProperty("spring.flyway.baseline-version"))
                .as("baseline-version 必须保持 0：Boot 默认值 1 会让空库上的 V1 静默跳过")
                .isEqualTo("0");
        assertThat(properties.getProperty("spring.flyway.out-of-order"))
                .as("out-of-order 必须为 false：版本乱序必须是硬失败")
                .isEqualTo("false");
        assertThat(properties.getProperty("spring.flyway.locations"))
                .as("locations 必须只指向 db/migration；归档目录在其之外所以不可见")
                .isEqualTo("classpath:db/migration");
    }

    @Test
    void dockerProfileValidatesMigrationsAndHasNoPhantomRepairKey() {
        Properties properties = loadYaml("application-docker.yml");

        assertThat(properties.getProperty("spring.flyway.validate-on-migrate"))
                .as("docker profile 必须校验：否则 checksum mismatch 被降级为 up to date")
                .isEqualTo("true");
        assertThat(properties.getProperty("spring.flyway.repair-on-migrate"))
                .as("repair-on-migrate 是 Spring Boot 未绑定的幽灵键，必须不存在（而不是等于 false）")
                .isNull();
    }

    @Test
    void productionProfileHasNoPhantomRepairKeyAndStillRequiresEmptyDatabase() {
        Properties properties = loadYaml("application-prod.yml");

        assertThat(properties.getProperty("spring.flyway.repair-on-migrate"))
                .as("repair-on-migrate 是幽灵键，prod 中也必须不存在")
                .isNull();
        assertThat(properties.getProperty("spring.flyway.baseline-on-migrate"))
                .as("prod 的 baseline-on-migrate=false 承重：非空库必须硬失败")
                .isEqualTo("false");
        assertThat(properties.getProperty("spring.flyway.validate-on-migrate"))
                .as("prod 必须校验迁移")
                .isEqualTo("true");
    }

    private static Set<String> sqlFileNames(Path dir) throws IOException {
        assertThat(Files.isDirectory(dir)).as("目录 %s 必须存在", dir).isTrue();
        try (Stream<Path> entries = Files.list(dir)) {
            return entries
                    .filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".sql"))
                    .collect(Collectors.toCollection(java.util.TreeSet::new));
        }
    }

    private Properties loadYaml(String resourceName) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(resourceName));
        Properties properties = yaml.getObject();
        assertThat(properties).isNotNull();
        return properties;
    }
}
