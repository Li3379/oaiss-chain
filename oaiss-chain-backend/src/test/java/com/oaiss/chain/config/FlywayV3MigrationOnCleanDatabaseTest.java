package com.oaiss.chain.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateOutput;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 在**真实 MySQL 空库**上跑一遍 Flyway V1 → V3，证明迁移真的被执行、且落在 right shape 上。
 *
 * <p><b>为什么必须有这个测试（本计划唯一的「Flyway 真跑过」证据）：</b>
 * {@code scripts/db/apply-baseline-scratch.sh} 用裸 mysql 客户端逐文件灌 SQL，
 * <b>不会创建 {@code flyway_schema_history}</b>。因此 {@code verify-db-baseline.sh}
 * 走的是 {@code skip_note} 分支，会跳过「行数 3 / version 集合 1,2,3」这两条断言。
 * 也就是说：只靠 scratch 门禁，本轮改的那两条 history 断言<b>从未被执行过</b>。
 * 本测试补上那一段。</p>
 *
 * <p><b>为什么不继承 {@link com.oaiss.chain.BaseIntegrationTest}：</b>
 * 那个基类显式禁用 Flyway（{@code spring.flyway.enabled=false}）并用
 * {@code ddl-auto: create-drop} 让 Hibernate 自己建表——正好与这里要验证的东西相反。
 * 本测试也不启 Spring 上下文：只需要 Flyway API + 一个空库。</p>
 *
 * @author OAISS Team
 */
@Testcontainers
class FlywayV3MigrationOnCleanDatabaseTest {

    /**
     * 把 Docker API 固定在 1.44，必须在 {@link #MYSQL} 字段初始化之前生效，
     * 因此写成静态块并放在容器字段**上方**（Java 静态初始化按文本顺序执行）。
     *
     * <p><b>为什么需要这一行（实测，不是防御性编程）：</b>本机 Docker Engine 报
     * {@code Server API 1.56}，而 testcontainers 1.19.7 内置的 docker-java 在
     * 协商版本时对 {@code GET /info} 收到 400，整体失败并抛
     * {@code IllegalStateException: Could not find a valid Docker environment}——
     * 看起来像「没装 Docker」，实际只是客户端版本协商不兼容。
     * 钉住 1.44 后同一台机器稳定通过（连续两次实测 5/5 绿）。</p>
     *
     * <p>放在测试里而不是要求调用方加 {@code -Dapi.version=...}：这是门禁，
     * 一个需要记得加参数的测试会在 CI 与别人机器上直接变红，而且症状会被误读成
     * 「环境没起」。钉住 API 版本只影响这次测试用的客户端，不改全局配置。</p>
     */
    static {
        if (System.getProperty("api.version") == null) {
            System.setProperty("api.version", "1.44");
        }
    }

    /** 迁移文件里的全部业务表 = V1 的 27 张 + V3 重建的 report_review_history。 */
    private static final int EXPECTED_BUSINESS_TABLES = 28;

    @Container
    private static final MySQLContainer<?> MYSQL =
            new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
                    .withDatabaseName("oaiss_flyway_v3")
                    .withUsername("oaiss")
                    .withPassword("oaiss");

    private static MigrateResult migrateResult;

    @BeforeAll
    static void runFlywayOnEmptyDatabase() {
        // baselineOnMigrate=false：空库必须从 V1 开始跑，不能先插一行 BASELINE 再跳过 V1。
        // baselineVersion="0"：Boot 的默认值 1 会让空库上的 V1 静默跳过（详情见
        // FlywayBaselineContractTest 的同名断言）。
        migrateResult = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .baselineVersion("0")
                .baselineOnMigrate(false)
                .load()
                .migrate();
    }

    @Test
    void flywayAppliesExactlyThreeMigrations() {
        assertThat(migrateResult.migrationsExecuted)
                .as("空库上必须执行 V1、V2、V3 三条迁移")
                .isEqualTo(3);

        Set<String> versions = new LinkedHashSet<>();
        for (MigrateOutput output : migrateResult.migrations) {
            versions.add(output.version == null ? "null" : output.version);
        }
        assertThat(versions)
                .as("执行的版本集合必须恰为 {1,2,3}")
                .containsExactly("1", "2", "3");
    }

    @Test
    void schemaHistoryHoldsExactlyThreeSuccessfulRows() throws Exception {
        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM flyway_schema_history")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("flyway_schema_history 必须恰 3 行")
                    .isEqualTo(3);
        }

        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT GROUP_CONCAT(version ORDER BY CAST(version AS DECIMAL(10,2))) "
                             + "FROM flyway_schema_history")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1))
                    .as("version 集合必须为 1,2,3")
                    .isEqualTo("1,2,3");
        }

        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NULL")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("不得出现 BASELINE 行（version IS NULL）——出现即说明 baselineOnMigrate 被打开了")
                    .isZero();
        }

        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 0")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("迁移必须全部成功")
                    .isZero();
        }
    }

    @Test
    void businessTableCountIsTwentyEight() throws Exception {
        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.tables "
                             + "WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' "
                             + "AND table_name <> 'flyway_schema_history'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("V1 的 27 张 + V3 重建的 report_review_history = 28 张业务表")
                    .isEqualTo(EXPECTED_BUSINESS_TABLES);
        }
    }

    @Test
    void reportReviewHistoryExistsWithItsUniqueKey() throws Exception {
        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.tables "
                             + "WHERE table_schema = DATABASE() AND table_name = 'report_review_history'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("V3 必须建出 report_review_history（REQ-S6-03 的事实源）")
                    .isEqualTo(1);
        }

        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) "
                             + "FROM information_schema.statistics "
                             + "WHERE table_schema = DATABASE() AND table_name = 'report_review_history' "
                             + "AND index_name = 'uk_rrh_report_round' AND non_unique = 0")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1))
                    .as("uk_rrh_report_round 的列序必须为 report_id, round_no——并发撞号由此被数据库拒绝")
                    .isEqualTo("report_id,round_no");
        }

        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.columns "
                             + "WHERE table_schema = DATABASE() AND table_name = 'report_review_history'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("10 列必须全部落库")
                    .isEqualTo(10);
        }
    }

    @Test
    void reportReviewHistoryHasCascadeForeignKeyToCarbonReport() throws Exception {
        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT delete_rule FROM information_schema.referential_constraints "
                             + "WHERE constraint_schema = DATABASE() "
                             + "AND constraint_name = 'fk_rrh_report'")) {
            assertThat(rs.next())
                    .as("fk_rrh_report 必须存在（V3 的 1 条外键，把总数补回 25）")
                    .isTrue();
            assertThat(rs.getString("delete_rule"))
                    .as("删报告时审核历史必须级联消失，与 V1 的外键口径一致")
                    .isEqualTo("CASCADE");
        }
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
