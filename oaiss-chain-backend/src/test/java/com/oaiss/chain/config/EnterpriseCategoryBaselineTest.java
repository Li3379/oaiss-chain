package com.oaiss.chain.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code enterprise.enterprise_category} 的基线文本契约测试。
 *
 * <p><b>为什么需要这个测试：</b>该列曾在 2026-11-19 被另一会话以「全仓零读写」
 * 为由当作死重删除（连带实体字段与三条种子值）。当时的判断成立，但 Phase 20
 * 正是要让它有读写——把一个阶段的核心前提当作死重删掉，等于用「现在没人用」
 * 否证「马上要有人用」。D-20-00 裁定加回，本类就是防止它被<strong>第二次</strong>
 * 删除的那道红灯。
 *
 * <p><b>为什么不启动 Spring 上下文：</b>与 {@link FlywayBaselineContractTest} 同理——
 * V1/V2 是否声明了该列是<strong>文件层面</strong>的事实，起容器只会更慢且覆盖不到
 * （测试 profile 是 H2 + {@code create-drop}，根本不执行 V1/V2）。
 *
 * <p><b>为什么断言必须按结构切段而不是「整段包含字符串」：</b>
 * V2 的注释里也写着 {@code POWER_GRID} / {@code POWER_GEN}（那是三个取值的
 * 人工核对依据）。整段包含式断言在列被删掉之后依然会绿——那正是要避免的假绿。
 * 所以这里按 {@code )} 行切出每条 VALUES，按位置断言第 11 个值。
 *
 * <p><b>region_code 的反向断言：</b>D-19-04 已裁定只落定全国因子、不做区域细分。
 * 加回 {@code enterprise_category} 时最可能的顺手错误是「既然恢复一列，不如把
 * region_code 也恢复」。这条断言让那个顺手错误直接变红。
 */
class EnterpriseCategoryBaselineTest {

    private static final Path MIGRATION_DIR = Path.of("src/main/resources/db/migration");
    private static final Path V1 = MIGRATION_DIR.resolve("V1__init_schema.sql");
    private static final Path V2 = MIGRATION_DIR.resolve("V2__seed_data.sql");

    /**
     * enterprise_category 在 INSERT 列清单里的 0 基下标（第 11 列）。
     * 顺序：id/user_id/enterprise_name/credit_code/address/industry/scale/
     * contact_person/contact_phone/cert_status/【enterprise_category】/created_at/updated_at
     * —— 与 V1 的建表顺序一致，便于人工比对。
     */
    private static final int CATEGORY_VALUE_INDEX = 10;

    @Test
    void v1DeclaresEnterpriseCategoryAsNullableVarchar32() throws IOException {
        String block = createTableBlock(Files.readString(V1), "enterprise");

        assertThat(block)
                .as("V1 的 CREATE TABLE `enterprise` 必须声明 enterprise_category —— "
                        + "Phase 20 的 D-20-00 要求该列存在（Phase 20 的核算口径分流依据）")
                .contains("enterprise_category");
        assertThat(block)
                .as("enterprise_category 必须是 VARCHAR(32) —— 实体声明了 length = 32，"
                        + "类型不一致会让 ddl-auto: validate 启动失败")
                .contains("VARCHAR(32)");
        assertThat(columnLine(block, "enterprise_category"))
                .as("enterprise_category 必须显式可空：NULL 是「制造业不适用」与"
                        + "「未标注待补全」两种真实语义，不是空串（D-20-00）")
                .contains("NULL")
                .doesNotContain("NOT NULL");
    }

    @Test
    void v1DoesNotRestoreRegionCode() throws IOException {
        String block = createTableBlock(Files.readString(V1), "enterprise");

        assertThat(block)
                .as("D-19-04 已裁定只落定全国因子、不做区域细分："
                        + "enterprise 建表不得恢复 region_code 列")
                .doesNotContain("region_code");
    }

    @Test
    void v2SeedsTheThreeCategoriesAtTheColumnPosition() throws IOException {
        EnterpriseInsert insert = parseEnterpriseInsert(Files.readString(V2));

        assertThat(insert.columns.size())
                .as("enterprise INSERT 的列清单与每条 VALUES 的位数必须一致，"
                        + "否则值会按位置错位（NULL 会静默落进 created_at 之类的列）")
                .isEqualTo(13);
        assertThat(insert.rows).hasSize(3);
        insert.rows.forEach(row -> assertThat(row)
                .as("每条 VALUES 必须是 13 个值，与列清单一一对应")
                .hasSize(insert.columns.size()));

        assertThat(insert.columns.get(CATEGORY_VALUE_INDEX))
                .as("第 11 列必须是 enterprise_category —— 列清单与 V1 保持同序才便于人工比对")
                .isEqualTo("enterprise_category");

        assertThat(insert.rows.get(0).get(CATEGORY_VALUE_INDEX))
                .as("企业 1（绿色能源科技，新能源）按电网口径核算 → POWER_GRID（D-20-00）")
                .isEqualTo("'POWER_GRID'");
        assertThat(insert.rows.get(1).get(CATEGORY_VALUE_INDEX))
                .as("企业 2（低碳制造，制造业）不属于发电 / 电网两类 → 裸 NULL 表示「不适用」；"
                        + "这是缺值降级路径唯一的真实样本，不得编造类别（D-20-00）")
                .isEqualTo("NULL");
        assertThat(insert.rows.get(2).get(CATEGORY_VALUE_INDEX))
                .as("企业 3（清洁能源发展，清洁能源）按发电口径核算 → POWER_GEN（D-20-00）")
                .isEqualTo("'POWER_GEN'");
    }

    // ==================== 内部方法 ====================

    /**
     * 从 V1 文本里截出单个 {@code CREATE TABLE `name` ( ... );} 段。
     *
     * <p>用 {@code indexOf} 定位起止而不是贪婪正则 —— 贪婪正则会把后面所有表
     * 一起吞进来，于是「enterprise 段内不含 region_code」这种反向断言永远为假绿。
     */
    private static String createTableBlock(String sql, String table) {
        String marker = "CREATE TABLE `" + table + "`";
        int start = sql.indexOf(marker);
        assertThat(start)
                .as("V1 中必须存在 %s 的建表语句", marker)
                .isGreaterThanOrEqualTo(0);
        int end = sql.indexOf("\n) ENGINE", start);
        assertThat(end)
                .as("%s 的建表语句必须以 ) ENGINE 收尾", marker)
                .isGreaterThan(start);
        return sql.substring(start, end);
    }

    /** 取某列在 CREATE TABLE 段内的完整定义行（已排除其他列的行） */
    private static String columnLine(String block, String column) {
        for (String line : block.split("\n")) {
            if (line.trim().startsWith("`" + column + "`")) {
                return line;
            }
        }
        return "";
    }

    /** V2 中企业 INSERT 的列清单与逐行值 */
    private record EnterpriseInsert(List<String> columns, List<List<String>> rows) {
    }

    /**
     * 解析 {@code INSERT INTO `enterprise` (...) VALUES (...), (...), (...);}。
     *
     * <p>先按 {@code );} 找到语句结尾，再按「行分隔符 + 下一行的左括号」切记录，
     * 每行按逗号切值。值里没有逗号（地址/名称均无），{@code NOW()} 里的括号不含逗号，
     * 因此逗号切分是安全的。
     */
    private static EnterpriseInsert parseEnterpriseInsert(String sql) {
        String marker = "INSERT INTO `enterprise`";
        int start = sql.indexOf(marker);
        assertThat(start)
                .as("V2 中必须存在 %s 的插入语句", marker)
                .isGreaterThanOrEqualTo(0);
        int close = sql.indexOf(");", start);
        assertThat(close).as("企业 INSERT 必须以 ); 收尾").isGreaterThan(start);
        // +2 把收尾的 `)` 也纳入：丢掉它会让最后一条 VALUES 少一个右括号，
        // 深度扫描只认前两条，第三条被静默漏掉——那正是本测试要防的「少一个值」类错误。
        String block = sql.substring(start, close + 2);

        int columnsOpen = block.indexOf('(', marker.length());
        int columnsClose = block.indexOf(')', columnsOpen);
        String columnsText = block.substring(columnsOpen + 1, columnsClose);

        List<String> columns = new ArrayList<>();
        for (String raw : columnsText.split(",")) {
            columns.add(raw.trim().replace("`", ""));
        }

        int valuesAt = block.indexOf("VALUES");
        assertThat(valuesAt)
                .as("企业 INSERT 必须显式写出 VALUES 关键字")
                .isGreaterThan(columnsClose);

        String rowsPart = block.substring(valuesAt + "VALUES".length()).trim();
        // 形如 (1, ...),\n(2, ...),\n(3, ...)
        List<String> rowTexts = new ArrayList<>();
        int depth = 0;
        int rowStart = -1;
        for (int i = 0; i < rowsPart.length(); i++) {
            char c = rowsPart.charAt(i);
            if (c == '(') {
                if (depth == 0) {
                    rowStart = i + 1;
                }
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0 && rowStart >= 0) {
                    rowTexts.add(rowsPart.substring(rowStart, i));
                    rowStart = -1;
                }
            }
        }
        assertThat(rowTexts)
                .as("企业 INSERT 应当解析出 3 条 VALUES 记录，实际 %d 条", rowTexts.size())
                .hasSize(3);

        List<List<String>> rows = new ArrayList<>();
        for (String rowText : rowTexts) {
            List<String> values = new ArrayList<>();
            for (String raw : rowText.split(",")) {
                values.add(raw.trim());
            }
            rows.add(values);
        }
        return new EnterpriseInsert(columns, rows);
    }
}
