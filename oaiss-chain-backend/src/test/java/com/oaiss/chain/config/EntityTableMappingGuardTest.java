package com.oaiss.chain.config;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 「V1 表集合 ↔ 实体 {@code @Table} 集合」双向守卫（D-18-06 验收要求）。
 *
 * <p><b>为什么需要这个测试：</b>{@code ddl-auto: validate} 只校验
 * 「实体 → 表」方向——实体里有字段但表里没列会启动失败；反过来
 * 「表存在但没有任何实体映射」则是<b>完全静默</b>的：启动通过、单测通过，
 * 但那张表永远没人能读写。Phase 17 删掉 4 列、加 3 张表，Phase 18 删掉
 * {@code Certificate}、重命名 {@code EnterpriseAdmission} 之后，
 * 这条静默缺口是最容易复发的地方。
 *
 * <p><b>为什么不连数据库：</b>测试 profile 的 {@code ddl-auto} 是
 * {@code create-drop}，跑的是 H2 自建 schema 而非 V1，连上去也测不到真实基线。
 * 故本类改为「解析 V1 的 SQL 文本 + 反射读实体注解」，纯 JUnit、无 Spring 上下文。
 *
 * <p><b>为什么用显式类名清单而不是 classpath 扫描：</b>本项目 pom 没有
 * {@code org.reflections} 依赖；{@code ClassPathScanningCandidateComponentProvider}
 * 在纯 JUnit 里对 {@code target/classes} 与 {@code target/test-classes} 双路径敏感。
 * 显式清单的失败模式恰好就是想要的信号——漏写一个类 → 表集合比实体集合多一张
 * → 断言红，失败消息里打印两个差集便于定位。
 *
 * <p><b>唯一例外：</b>{@code flyway_schema_history} 由 Flyway 自建，不属于 V1，
 * 也不该有 {@code @Entity}。这是本节唯一被显式承认的例外，写在测试里而非靠记忆。
 *
 * @author OAISS Team
 */
class EntityTableMappingGuardTest {

    private static final String ENTITY_PACKAGE = "com.oaiss.chain.entity.";

    private static final String V1_RESOURCE = "db/migration/V1__init_schema.sql";
    private static final String V3_RESOURCE = "db/migration/V3__report_review_history.sql";

    /**
     * 实体类名清单。顺序保持与「V1 文件顺序 + V3 追加项」一致，便于人工核对。
     *
     * <p>清单即断言：漏写一个 → 表集合比实体集合多一张 → 红灯。</p>
     */
    private static final List<String> ENTITY_CLASS_NAMES = List.of(
            "AccountPermissionList",
            "AuctionOrder",
            "CarbonCoinAccount",
            "CarbonCoinTransaction",
            "CarbonNeutralProject",
            "CarbonReport",
            "CreditEvent",
            "CreditScore",
            "EmissionRating",
            "Enterprise",
            "EnterpriseQualification",
            "IndustryBenchmark",
            "MatchingResult",
            "Notification",
            "OperationLog",
            "OutboxMessage",
            "QuotaAccount",
            "QuotaTransaction",
            "RegulatoryFinding",
            "ReportChainRecord",
            "ReportReviewHistory",
            "Reviewer",
            "ReviewerQualification",
            "RsaKeyPair",
            "ThirdPartyOrg",
            "TradeAudit",
            "Transaction",
            "User");

    /**
     * V1 声明的业务表数。**永远只有 27 张**——V1 是终态基线，不允许回头追加。
     *
     * <p>与 {@link #EXPECTED_TABLE_COUNT} 分开是必要的：两者曾是同一个常量，
     * 直接把它改成 28 会让 {@code v1DeclaresTwentySevenBusinessTables()} 立刻红
     * （V1 里不可能有 28 张）。</p>
     */
    private static final int V1_TABLE_COUNT = 27;

    /**
     * 「V1 ∪ V3 合并后」的业务表数，也是实体数（双向锁死）。
     */
    private static final int EXPECTED_TABLE_COUNT = 28;

    /** 只匹配 {@code CREATE TABLE `name`}——V1 用反引号包裹表名 */
    private static final Pattern CREATE_TABLE = Pattern.compile("CREATE TABLE `([^`]+)`");

    @Test
    void v1DeclaresTwentySevenBusinessTables() throws IOException {
        Set<String> tables = tableNamesFromV1();

        assertThat(tables)
                .as("V1 应声明 %d 张业务表，实际 %d 张：%s", V1_TABLE_COUNT, tables.size(), tables)
                .hasSize(V1_TABLE_COUNT);
    }

    @Test
    void entityTableNamesEqualV1AndV3TableNames() throws IOException {
        Set<String> businessTables = mergedBusinessTables();
        Set<String> entityTables = entityTableNames();

        // 失败消息里带上两个差集：只知道「不相等」无法定位漏了哪张表
        Set<String> missingEntities = new TreeSet<>(businessTables);
        missingEntities.removeAll(entityTables);
        Set<String> orphanEntities = new TreeSet<>(entityTables);
        orphanEntities.removeAll(businessTables);

        assertThat(entityTables)
                .as("实体 @Table 集合必须与「V1 ∪ V3」表集合相等。表无实体=%s，实体无表=%s",
                        missingEntities, orphanEntities)
                .isEqualTo(businessTables);
    }

    @Test
    void flywayHistoryIsTheOnlyTableWithoutEntity() throws IOException {
        Set<String> v1Tables = tableNamesFromV1();
        Set<String> entityTables = entityTableNames();

        // flyway_schema_history 由 Flyway 自建、不在 V1 —— 把它写成显式断言而不是注释
        assertThat(v1Tables).doesNotContain("flyway_schema_history");
        assertThat(entityTables).doesNotContain("flyway_schema_history");
        assertThat(entityTables)
                .as("28 张业务表对应 28 个实体，没有额外实体")
                .hasSize(EXPECTED_TABLE_COUNT);
    }

    @Test
    void deadEntitiesAndTablesAreGone() throws Exception {
        Set<String> v1Tables = tableNamesFromV1();

        // Phase 18 删掉的表与实体：Certificate（D-18-03）、
        // EnterpriseAdmission（改名为 EnterpriseQualification，D-18-02）
        assertThat(v1Tables)
                .as("certificate 与 enterprise_admission 两张表应已删除")
                .doesNotContain("certificate", "enterprise_admission");

        // 2026-11-19 死重切除留下的两张确实零运行期访问的表。
        //
        // report_review_history 也仍在实参里——但它断言的是「缺席于 V1 基线」，
        // 不是「这张表不该存在」。该表是活结构，由 V3 按版本引入（见本方法末尾的
        // 三条追加断言），所以「不能回填进 V1」这条守卫仍然为真且仍然有意义。
        assertThat(v1Tables)
                .as("user_type_list / entry_permission 已确认零注入零写入、应从 V1 移除；"
                        + "report_review_history 不属于 V1 基线（Phase 22 由 V3 重建，见 REQ-S6-03）")
                .doesNotContain("user_type_list", "report_review_history", "entry_permission");

        // 棘轮记录（D-22-01 / REQ-S6-03）：
        //   原判据：report_review_history 必须不存在（2026-11-19 按「全仓零读写」切除死表）。
        //   新判据：report_review_history 必须存在，由 V3 建出，且**不属于** V1 基线。
        //   为何更强：原判据只证明「死结构消失」；新判据同时证明「活结构按版本引入」
        //            +「没有回填进基线」——后一半正是本类原本守不住的地方。
        Set<String> v3Tables = tableNamesFromV3();
        assertThat(mergedBusinessTables())
                .as("merge 后的业务表集合必须包含 report_review_history（Phase 22 由 V3 重建）")
                .contains("report_review_history");
        assertThat(v3Tables)
                .as("V3 必须声明 report_review_history")
                .contains("report_review_history");
        assertThat(v1Tables)
                .as("report_review_history 不得出现在 V1 基线里——它由 V3 按版本引入，不能回填基线")
                .doesNotContain("report_review_history");

        assertThrows(ClassNotFoundException.class,
                () -> Class.forName(ENTITY_PACKAGE + "Certificate"),
                "Certificate 实体应已删除（D-18-03）");
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName(ENTITY_PACKAGE + "EnterpriseAdmission"),
                "EnterpriseAdmission 应已改名为 EnterpriseQualification（D-18-02）");

        // 改名后的实体必须存在
        assertThat(Class.forName(ENTITY_PACKAGE + "EnterpriseQualification")).isNotNull();
    }

    // ==================== 内部方法 ====================

    /** 从 V1 的 SQL 文本提取 {@code CREATE TABLE} 的表名集合 */
    private Set<String> tableNamesFromV1() throws IOException {
        return tableNamesFrom(V1_RESOURCE);
    }

    /** 从 V3 的 SQL 文本提取 {@code CREATE TABLE} 的表名集合 */
    private Set<String> tableNamesFromV3() throws IOException {
        return tableNamesFrom(V3_RESOURCE);
    }

    /**
     * V1 ∪ V3 的业务表并集。
     *
     * <p>用 {@link TreeSet} 保证失败消息里两个差集的排序稳定——否则同一次失败
     * 两次运行可能打印不同顺序，diff 时噪音大。</p>
     */
    private Set<String> mergedBusinessTables() throws IOException {
        Set<String> merged = new TreeSet<>(tableNamesFromV1());
        merged.addAll(tableNamesFromV3());
        return merged;
    }

    private Set<String> tableNamesFrom(String resource) throws IOException {
        String sql = new ClassPathResource(resource)
                .getContentAsString(StandardCharsets.UTF_8);
        Set<String> tables = new LinkedHashSet<>();
        Matcher matcher = CREATE_TABLE.matcher(sql);
        while (matcher.find()) {
            tables.add(matcher.group(1));
        }
        return tables;
    }

    /**
     * 反射读取实体类的 {@code @Table(name)}，组成表名集合。
     *
     * <p>{@code User} 的注解写作 {@code @Table(name = "`user`")}，取 {@code name()}
     * 后必须剥离反引号，否则集合永不相等——这是本类最容易被忽略的一处。
     */
    private Set<String> entityTableNames() {
        Set<String> tables = new LinkedHashSet<>();
        for (String simpleName : ENTITY_CLASS_NAMES) {
            Class<?> clazz;
            try {
                clazz = Class.forName(ENTITY_PACKAGE + simpleName);
            } catch (ClassNotFoundException e) {
                throw new AssertionError("实体类不存在：" + ENTITY_PACKAGE + simpleName, e);
            }
            assertThat(clazz.isAnnotationPresent(Entity.class))
                    .as("%s 必须标注 @Entity", simpleName)
                    .isTrue();
            Table table = clazz.getAnnotation(Table.class);
            assertThat(table)
                    .as("%s 必须标注 @Table", simpleName)
                    .isNotNull();
            tables.add(table.name().replace("`", ""));
        }
        return tables;
    }
}
