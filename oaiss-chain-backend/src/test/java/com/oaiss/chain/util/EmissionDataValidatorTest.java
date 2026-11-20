package com.oaiss.chain.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.excel.TemplateFieldRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EmissionDataValidatorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    // ==================== 煤质量级校验的测试夹具 ====================

    /**
     * 国标口径与内部口径的换算系数（恒为 1000）。
     *
     * <p>用例里所有边界值都由窗口 ×1000 派生，不硬编码 5000/40000/12/45 ——
     * 硬编码会在窗口调整时静默失效，反而变成一条假的护航用例。</p>
     */
    private static final BigDecimal CALIBER_FACTOR = BigDecimal.valueOf(1000);

    /** 五个煤种前缀（与 validator 的遍历顺序一致，报错时用中文名断言）。 */
    private static final List<String> COAL_PREFIXES = List.of(
            "rawCoal", "cleanedCoal", "otherWashedCoal", "briquette", "otherCoal");

    private static final Map<String, String> COAL_CN_NAMES = Map.of(
            "rawCoal", "原煤",
            "cleanedCoal", "洗精煤",
            "otherWashedCoal", "其他洗煤",
            "briquette", "型煤",
            "otherCoal", "其他煤");

    /** 国标口径 NCV 窗口下界（registry 的 [5, 40] GJ/t ×1000）。 */
    private static BigDecimal ncvMin() {
        return TemplateFieldRegistry.coalNcvWindow().min().multiply(CALIBER_FACTOR);
    }

    private static BigDecimal ncvMax() {
        return TemplateFieldRegistry.coalNcvWindow().max().multiply(CALIBER_FACTOR);
    }

    /** 国标口径 CC 窗口下界（registry 的 [0.012, 0.045] tC/GJ ×1000）。 */
    private static BigDecimal ccMin() {
        return TemplateFieldRegistry.coalCcWindow().min().multiply(CALIBER_FACTOR);
    }

    private static BigDecimal ccMax() {
        return TemplateFieldRegistry.coalCcWindow().max().multiply(CALIBER_FACTOR);
    }

    /** 拼一个带 nationalStandardInputs 的最小发电载荷；已是国标口径（kJ/kg、tC/TJ）。 */
    private static String payloadWithInputs(Map<String, Object> inputs) {
        StringBuilder sb = new StringBuilder("{\"scope1\":[{\"activity_data\":100.0,\"emission_factor\":2.5}],"
                + "\"nationalStandardInputs\":{");
        boolean first = true;
        for (Map.Entry<String, Object> e : inputs.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
        }
        return sb.append("}}").toString();
    }

    private static String singleKeyPayload(String key, String rawJsonValue) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put(key, rawJsonValue);
        return payloadWithInputs(inputs);
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    @Test
    @DisplayName("validateAndParse - 正常结构化数组核算载荷计算正确")
    void testStructuredArrayPayload() {
        String json = """
                {
                  "scope1": [
                    { "name": "燃煤锅炉", "activity_data": 100.0, "emission_factor": 2.5 }
                  ],
                  "scope2": [
                    { "name": "购入电网电力", "activity_data": 200.0, "emission_factor": 0.5 }
                  ],
                  "scope3": [
                    { "name": "商务差旅", "activity_data": 10.0, "emission_factor": 1.2 }
                  ]
                }
                """;

        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, objectMapper);

        assertNotNull(totals);
        assertEquals(4, totals.length);
        assertEquals(new BigDecimal("250.00"), totals[0].setScale(2)); // scope1: 100 * 2.5 = 250
        assertEquals(new BigDecimal("100.00"), totals[1].setScale(2)); // scope2: 200 * 0.5 = 100
        assertEquals(new BigDecimal("12.00"), totals[2].setScale(2));  // scope3: 10 * 1.2 = 12
        assertEquals(new BigDecimal("362.00"), totals[3].setScale(2)); // total: 362
    }

    @Test
    @DisplayName("validateAndParse - 标量简写核算载荷计算正确")
    void testScalarShorthandPayload() {
        String json = """
                {
                  "scope1": 150.5,
                  "scope2": 80.25,
                  "scope3": 10.0,
                  "totalEmission": 240.75
                }
                """;

        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, objectMapper);

        assertNotNull(totals);
        assertEquals(new BigDecimal("150.50"), totals[0].setScale(2));
        assertEquals(new BigDecimal("80.25"), totals[1].setScale(2));
        assertEquals(new BigDecimal("10.00"), totals[2].setScale(2));
        assertEquals(new BigDecimal("240.75"), totals[3].setScale(2));
    }

    @Test
    @DisplayName("validateAndParse - 拦截标量负数排放漏洞（漏洞报告Case 1: scope1=-100.5, scope2=-50.0）")
    void testRejectsNegativeScalarEmissions() {
        String json = "{\"scope1\": -100.5, \"scope2\": -50.0}";

        CarbonException ex = assertThrows(CarbonException.class, () ->
                EmissionDataValidator.validateAndParse(json, objectMapper));

        assertTrue(ex.getMessage().contains("不能为负数"));
    }

    @Test
    @DisplayName("validateAndParse - 拦截负数字符串绕过（漏洞报告Case 2: 负数字符串）")
    void testRejectsNegativeStringEmissions() {
        String json = "{\"scope1\": \"-100.5\", \"scope2\": 50.0}";

        CarbonException ex = assertThrows(CarbonException.class, () ->
                EmissionDataValidator.validateAndParse(json, objectMapper));

        assertTrue(ex.getMessage().contains("不能为负数"));
    }

    @Test
    @DisplayName("validateAndParse - 拦截嵌套数组中的负数活动水平数据")
    void testRejectsNegativeActivityDataInArray() {
        String json = """
                {
                  "scope1": [
                    { "name": "燃煤", "activity_data": -50.0, "emission_factor": 2.0 }
                  ]
                }
                """;

        CarbonException ex = assertThrows(CarbonException.class, () ->
                EmissionDataValidator.validateAndParse(json, objectMapper));

        assertTrue(ex.getMessage().contains("不能为负数"));
    }

    @Test
    @DisplayName("validateAndParse - 拦截嵌套数组中的负数排放因子")
    void testRejectsNegativeEmissionFactorInArray() {
        String json = """
                {
                  "scope1": [
                    { "name": "燃煤", "activity_data": 50.0, "emission_factor": -1.5 }
                  ]
                }
                """;

        CarbonException ex = assertThrows(CarbonException.class, () ->
                EmissionDataValidator.validateAndParse(json, objectMapper));

        assertTrue(ex.getMessage().contains("不能为负数"));
    }

    @Test
    @DisplayName("validateAndParse - 拦截负数总排放量字段")
    void testRejectsNegativeTotalEmission() {
        String json = "{\"scope1\": 100.0, \"totalEmission\": -200.0}";

        CarbonException ex = assertThrows(CarbonException.class, () ->
                EmissionDataValidator.validateAndParse(json, objectMapper));

        assertTrue(ex.getMessage().contains("不能为负数"));
    }

    // ==================== 凭证编号 vs 真负数（REQ-S1-05 / T-19-21 / T-19-22）====================

    /**
     * 官方凭证编号带连字符前缀时不得触发「不能为负数」。
     *
     * <p><b>这条用例锁的是什么：</b>{@code assertNoNegativeValues} 递归遍历整棵 JSON 树，
     * 每个字符串叶子都要过一遍负数判定。当前实现只对 {@code startsWith("-")} 的字符串做
     * {@code new BigDecimal(text)}，解析失败（{@code NumberFormatException}）即放行——
     * 这正好让 {@code 晋环核告〔2026〕-0123} 通过。</p>
     *
     * <p><b>它防的是什么：</b>若有人把字符串分支改成「一律当数值」或「加一层白名单」，
     * 所有带连字符的官方编号会被当场误拒（T-19-22：官方凭证格式误拒）。这正是
     * REQ-S1-05 的验收原文，而现状之所以没暴露问题，是因为真实凭证编号恰好不以
     * {@code -} 开头——那是运气，不是保证。</p>
     */
    @Test
    @DisplayName("凭证编号带连字符前缀时正常解析，不触发「不能为负数」")
    void testVoucherNoWithHyphenPrefixPasses() {
        String json = """
                {"scope1":2000,"scope2":24000,
                 "dataSource":{"type":"THIRD_PARTY_REPORT",
                               "voucherNo":"晋环核告〔2026〕-0123",
                               "issuer":"山西省生态环境厅",
                               "issuedOn":"2026-03-15"}}
                """;

        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, objectMapper);

        assertEquals(4, totals.length, "四元组 [scope1, scope2, scope3, total] 长度固定");
        assertEquals(0, new BigDecimal("2000").compareTo(totals[0]),
                "scope1 必须是 2000，实际: " + totals[0]);
        assertEquals(0, new BigDecimal("24000").compareTo(totals[1]),
                "scope2 必须是 24000，实际: " + totals[1]);
        assertEquals(0, new BigDecimal("26000").compareTo(totals[3]),
                "总量必须是 26000，实际: " + totals[3]);
    }

    /**
     * 同一棵树下真正的数值负数仍被拒——放行凭证不等于放行负排放。
     *
     * <p><b>为什么必须有这条对照：</b>只有「凭证放行」一条用例时，把整个负数校验删掉
     * 也能全绿。这条把「放行」与「失效」区分开：{@code activity_data:-100} 必须抛 3001。</p>
     *
     * <p>载荷里同时放了 {@code voucherNo:"-0123"}（可解析的负数文本）作为干扰项。
     * 断言点名 {@code activity_data}，是为了证明拦下这份载荷的是<b>真实的数值负数</b>，
     * 而不是那个凭证字符串——两条路径的触发理由不能混为一谈。</p>
     */
    @Test
    @DisplayName("同一棵树下真负数活动水平仍被拒：凭证放行不等于放行负排放")
    void testRealNegativeStillRejectedBesideVoucher() {
        String json = """
                {"scope1":[{"activity_data":-100,"emission_factor":0.5}],
                 "dataSource":{"voucherNo":"-0123","type":"METERED"},
                 "scope2":24000}
                """;

        CarbonException ex = assertThrows(CarbonException.class, () ->
                        EmissionDataValidator.validateAndParse(json, objectMapper),
                "activity_data=-100 是真实的负排放，必须被拒");

        assertTrue(ex.getMessage().contains("不能为负数"),
                "文案必须含「不能为负数」，实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("activity_data"),
                "必须指出触发的字段是 activity_data（不是凭证编号），实际: " + ex.getMessage());
    }

    /**
     * 「startsWith('-') 且能解析成数字才拒」的判据钉死。
     *
     * <p>分两次调用构成对照：数字字符串负数必须拒；同形但不以 {@code -} 开头的自由文本
     * 必须放行。判据一旦从「能否解析成负数」漂移成「是否含连字符」或「是否以任何符号开头」，
     * 两条里必有一条变红。</p>
     */
    @Test
    @DisplayName("数字字符串负数仍被拒、非数字凭证字符串放行（startsWith('-') 判据）")
    void testNumericStringNegativeRejectedButVoucherPasses() {
        String numericNegative = "{\"scope1\":\"-100.5\"}";

        CarbonException ex = assertThrows(CarbonException.class, () ->
                        EmissionDataValidator.validateAndParse(numericNegative, objectMapper),
                "字符串 \"-100.5\" 能解析成负数，必须被拒");

        assertTrue(ex.getMessage().contains("不能为负数"),
                "文案必须含「不能为负数」，实际: " + ex.getMessage());

        String voucherLike = "{\"scope1\":100,"
                + "\"dataSource\":{\"voucherNo\":\"NO-2026-0001\",\"type\":\"OFFICIAL_DEFAULT\"}}";

        BigDecimal[] totals = assertDoesNotThrow(
                () -> EmissionDataValidator.validateAndParse(voucherLike, objectMapper),
                "凭证编号不是排放数值，不得参与负数判定");

        assertEquals(0, new BigDecimal("100").compareTo(totals[0]),
                "scope1 必须是 100，实际: " + totals[0]);
    }

    @Test
    @DisplayName("validateAndParse - 空载荷或空对象返回零值")
    void testEmptyAndBlankPayload() {
        BigDecimal[] zero1 = EmissionDataValidator.validateAndParse(null, objectMapper);
        assertEquals(BigDecimal.ZERO, zero1[3]);

        BigDecimal[] zero2 = EmissionDataValidator.validateAndParse("   ", objectMapper);
        assertEquals(BigDecimal.ZERO, zero2[3]);

        BigDecimal[] zero3 = EmissionDataValidator.validateAndParse("{}", objectMapper);
        assertEquals(BigDecimal.ZERO, zero3[3]);
    }


    /**
     * C-06：非对象根 / 畸形 JSON 必须报错，不得静默返回全 0。
     *
     * <p>历史行为是静默归零，于是「报告创建成功、totalEmission=0」这种最危险的组合
     * 无人察觉——真实排放被记成 0，后续评级/配额/交易全部失真。</p>
     */
    @Test
    @DisplayName("C-06: 畸形载荷抛错而非静默归零")
    void testMalformedPayloadThrowsInsteadOfSilentZero() {
        // 纯文本
        assertThrows(CarbonException.class,
                () -> EmissionDataValidator.validateAndParse("not-a-json", objectMapper),
                "纯文本应抛错");
        // 标量根
        assertThrows(CarbonException.class,
                () -> EmissionDataValidator.validateAndParse("123", objectMapper),
                "标量根应抛错");
        // 非空数组根（结构错误，不是「无数据」的表达）
        assertThrows(CarbonException.class,
                () -> EmissionDataValidator.validateAndParse("[1,2,3]", objectMapper),
                "非空数组根应抛错");
    }

    @Test
    @DisplayName("C-06b: 空数组与 JSON null 仍视为合法的零排放")
    void testEmptyArrayAndNullStillZero() {
        BigDecimal[] emptyArr = EmissionDataValidator.validateAndParse("[]", objectMapper);
        assertEquals(BigDecimal.ZERO, emptyArr[3]);

        BigDecimal[] jsonNull = EmissionDataValidator.validateAndParse("null", objectMapper);
        assertEquals(BigDecimal.ZERO, jsonNull[3]);
    }


    /**
     * D8：SF6 泄漏排放必须被解析器读取并计入总量。
     *
     * <p>历史缺陷：`sf6` 键从未被读取，于是 `{"scope2":1000,"sf6":717}`
     * 会被静默算成 total=1000，丢失 717 吨 SF6 泄漏排放。
     * 电网企业若按此结构提交，SF6 完全不进库、不进评级、不进链。</p>
     */
    @Test
    @DisplayName("D8: sf6 计入总量（不写 totalEmission 也不丢）")
    void testSf6IncludedInTotal() {
        String payload = "{\"scope2\":1000,\"sf6\":717}";
        BigDecimal[] r = EmissionDataValidator.validateAndParse(payload, objectMapper);

        assertEquals(0, new BigDecimal("1000").compareTo(r[1]), "scope2 应为 1000");
        assertEquals(0, new BigDecimal("1717").compareTo(r[3]),
                "总量应为 scope2 + sf6 = 1717，实际 " + r[3]);
    }

    @Test
    @DisplayName("D8b: sf6 与 desulf / transmissionLoss 同时存在时全部累加")
    void testAllProcessEmissionsAccumulate() {
        String payload = "{\"scope1\":100,\"desulf\":20,\"transmissionLoss\":30,\"sf6\":50}";
        BigDecimal[] r = EmissionDataValidator.validateAndParse(payload, objectMapper);

        assertEquals(0, new BigDecimal("200").compareTo(r[3]),
                "总量应为 100+20+30+50=200，实际 " + r[3]);
    }

    @Test
    @DisplayName("D8c: 无 sf6 键时行为不变（不影响存量报告）")
    void testAbsentSf6DoesNotChangeTotal() {
        String payload = "{\"scope1\":100,\"scope2\":200}";
        BigDecimal[] r = EmissionDataValidator.validateAndParse(payload, objectMapper);

        assertEquals(0, new BigDecimal("300").compareTo(r[3]));
    }

    // ==================== REQ-S5-03：未申报 ≠ 0 ====================

    /**
     * 两数载荷（只有 scope1 + scope2）的三项过程排放必须是 {@code null}，不是 0。
     *
     * <p><b>为什么必须是 null：</b>「企业没有申报脱硫排放」与「企业申报了 0 吨脱硫排放」
     * 是两个不同的事实。旧实现把前者压成 {@code BigDecimal.ZERO}，于是两数报告上链后
     * 链上留下「0 吨」，对账时又与库侧的 0 判成「一致」——一次从未发生的申报被
     * 永久固化成审计事实（T-21-07）。</p>
     *
     * <p>断言三个元素<b>逐个</b>为 null，而不是「长度为 3」：后者在三个元素都是 0 时也通过。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 两数载荷（无过程排放键）返回 null/null/null，未申报不被当作 0")
    void parseProcessEmissions_twoNumberPayload_returnsNullElements() {
        String twoNumber = "{\"scope1\":2000,\"scope2\":24000,"
                + "\"nationalStandardInputs\":{\"gridEmissionFactor\":0.5703}}";

        BigDecimal[] process = EmissionDataValidator.parseProcessEmissions(twoNumber, objectMapper);

        assertEquals(3, process.length, "三元组长度固定");
        assertNull(process[0], "desulf 未申报 → null（不是 ZERO）");
        assertNull(process[1], "transmissionLoss 未申报 → null（不是 ZERO）");
        assertNull(process[2], "sf6 未申报 → null（不是 ZERO）");
    }

    /**
     * 显式 0 仍是 0，显式数值原样提取，未填的第三项是 null —— 三者必须同时成立。
     *
     * <p>这条与上一条成对：只有「全部 null」一条用例时，把整个方法改成恒返回
     * {@code {null,null,null}} 也能全绿。这里锁定「显式 0 与未申报不可互换」：
     * {@code "desulf": 0.0} 必须得到 {@code BigDecimal.ZERO} 而不是 null，
     * 否则「申报了 0」又被抹成「未申报」，方向反了一次同样错。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 显式 0 与显式数值原样返回，未填项仍为 null（三态可区分）")
    void parseProcessEmissions_withExplicitZeroOrValue_returnsCorrectBigDecimal() {
        String payload = "{\"scope1\":100,\"desulf\":0.0,\"sf6\":12.3}";

        BigDecimal[] process = EmissionDataValidator.parseProcessEmissions(payload, objectMapper);

        assertNotNull(process[0], "显式申报 0 吨必须保留为 0，不得退化成「未申报」");
        assertEquals(0, BigDecimal.ZERO.compareTo(process[0]),
                "desulf 显式填 0.0 → ZERO，实际: " + process[0]);
        assertNull(process[1], "transmissionLoss 未填 → null");
        assertNotNull(process[2], "sf6 显式填 12.3 必须被提取");
        assertEquals(0, new BigDecimal("12.3").compareTo(process[2]),
                "sf6 应为 12.3，实际: " + process[2]);
    }

    /**
     * 空白 / 非对象根 / 无法解析 一律 null，不抛异常（上链主流程不许被过程排放拖垮）。
     *
     * <p>这条同时锁定「异常兜底不得回退成 0」：旧实现三处兜底都返回 ZERO，
     * 改语义时最容易漏掉的正是兜底分支——正常路径改对了，坏数据一来又变回 0。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 空白/非对象/坏 JSON 的过程排放兜底为 null，且不抛异常")
    void parseProcessEmissions_blankOrMalformed_fallsBackToNull() {
        for (String payload : new String[]{null, "", "   ", "[]", "123", "not-a-json"}) {
            BigDecimal[] process = assertDoesNotThrow(
                    () -> EmissionDataValidator.parseProcessEmissions(payload, objectMapper),
                    "过程排放解析不得抛异常（上链主流程不能被拖垮）: " + payload);
            assertEquals(3, process.length);
            assertNull(process[0], "兜底必须是 null 而非 0，输入: " + payload);
            assertNull(process[1], "兜底必须是 null 而非 0，输入: " + payload);
            assertNull(process[2], "兜底必须是 null 而非 0，输入: " + payload);
        }
    }

    /**
     * 总排放量的计算不受 null 语义影响：未申报的过程排放按 0 参与求和。
     *
     * <p>{@code validateAndParse} 与 {@code parseProcessEmissions} 服务两个不同问题
     * （「总量是多少」vs「哪几项申报过」），把后者改成 null 不得反向污染前者。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 未申报过程排放不改变总排放量（null 语义不污染求和）")
    void validateAndParse_undeclaredProcessEmissions_doNotChangeTotal() {
        BigDecimal[] totals = EmissionDataValidator.validateAndParse(
                "{\"scope1\":2000,\"scope2\":24000}", objectMapper);

        assertEquals(0, new BigDecimal("26000").compareTo(totals[3]),
                "总量应为 2000+24000=26000，实际: " + totals[3]);
    }

    // ==================== T-15-26 / T-15-27：煤质量级校验 ====================

    /**
     * 合法国标口径载荷通过，且汇总结果与不带 nationalStandardInputs 时完全一致。
     *
     * <p>这条同时守住「量级校验不得改变汇总算法」：nationalStandardInputs 只是留档，
     * 不参与四列求和。</p>
     */
    @Test
    @DisplayName("量级: 合法国标口径（20908 kJ/kg / 27.84 tC/TJ）通过且四列汇总不变")
    void testMagnitude_legalNationalStandardValuesPass() {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("rawCoalFc", "10000");
        inputs.put("rawCoalNcv", "20908");
        inputs.put("rawCoalCc", "27.84");
        inputs.put("templateType", "\"POWGEN_25\"");

        BigDecimal[] withInputs = EmissionDataValidator.validateAndParse(
                payloadWithInputs(inputs), objectMapper);
        BigDecimal[] withoutInputs = EmissionDataValidator.validateAndParse(
                "{\"scope1\":[{\"activity_data\":100.0,\"emission_factor\":2.5}]}", objectMapper);

        for (int i = 0; i < 4; i++) {
            assertEquals(0, withoutInputs[i].compareTo(withInputs[i]),
                    "nationalStandardInputs 不得影响第 " + i + " 列汇总值");
        }
        assertEquals(0, new BigDecimal("250").compareTo(withInputs[3]));
    }

    /**
     * 把 GJ/t 当 kJ/kg 填（20908 被误除以 1000 → 20.908）必须被拒绝。
     *
     * <p>这是 T-15-26 的核心场景：企业把化验单的 GJ/t 值贴进了 kJ/kg 字段，
     * 排放量会小 1000 倍而无人察觉。</p>
     */
    @Test
    @DisplayName("量级: rawCoalNcv 填成 GJ/t 口径（20.908）被拒绝，消息含中文名/实际值/窗口")
    void testMagnitude_rejectsNcvEnteredInGjPerTon() {
        CarbonException ex = assertThrows(CarbonException.class, () ->
                EmissionDataValidator.validateAndParse(
                        singleKeyPayload("rawCoalNcv", "20.908"), objectMapper));

        String msg = ex.getMessage();
        assertTrue(msg.contains("原煤低位发热量"), "消息须含参数中文名，实际: " + msg);
        assertTrue(msg.contains("20.908"), "消息须含实际值，实际: " + msg);
        assertTrue(msg.contains(plain(ncvMin())) && msg.contains(plain(ncvMax())),
                "消息须含国标口径窗口（与用户输入同口径），实际: " + msg);
        assertTrue(msg.contains("kJ/kg"), "消息须含单位，实际: " + msg);
    }

    /**
     * 把 tC/GJ 当 tC/TJ 填（27.84 被误除以 1000 → 0.02784）必须被拒绝。
     */
    @Test
    @DisplayName("量级: rawCoalCc 填成 tC/GJ 口径（0.02784）被拒绝")
    void testMagnitude_rejectsCcEnteredInTcPerGj() {
        CarbonException ex = assertThrows(CarbonException.class, () ->
                EmissionDataValidator.validateAndParse(
                        singleKeyPayload("rawCoalCc", "0.02784"), objectMapper));

        String msg = ex.getMessage();
        assertTrue(msg.contains("原煤单位热值含碳量"), "消息须含参数中文名，实际: " + msg);
        assertTrue(msg.contains("0.02784"), "消息须含实际值，实际: " + msg);
        assertTrue(msg.contains("tC/TJ"), "消息须含单位，实际: " + msg);
    }

    /**
     * 10 个煤质键逐个越界都被拒绝，且消息能定位到具体煤种与参数。
     *
     * <p>逐键而非抽样：某个键漏判在抽样用例里会静默通过，
     * 而这里的失败信息会直接点名是哪个键。</p>
     */
    @Test
    @DisplayName("量级: 五煤种 × NCV/CC 共 10 个键逐键越界都被拒绝，且消息含对应中文名")
    void testMagnitude_eachOfTenKeysRejectedIndividually() {
        for (String prefix : COAL_PREFIXES) {
            // NCV：填成内部口径 GJ/t 值（如 20.908），远低于国标口径下限
            assertMagnitudeRejected(prefix + "Ncv", "20.908",
                    COAL_CN_NAMES.get(prefix) + "低位发热量");
            // CC：填成内部口径 tC/GJ 值（如 0.02784），远低于国标口径下限
            assertMagnitudeRejected(prefix + "Cc", "0.02784",
                    COAL_CN_NAMES.get(prefix) + "单位热值含碳量");
        }
    }

    private void assertMagnitudeRejected(String key, String value, String expectedCnLabel) {
        CarbonException ex = assertThrows(CarbonException.class, () ->
                        EmissionDataValidator.validateAndParse(singleKeyPayload(key, value), objectMapper),
                key + " 越界值 " + value + " 应被拒绝");
        if (expectedCnLabel != null) {
            assertTrue(ex.getMessage().contains(expectedCnLabel),
                    key + " 的报错消息须含「" + expectedCnLabel + "」，实际: " + ex.getMessage());
        }
    }

    /**
     * 0 表示「本期无消耗/未启用该煤种」，必须放行。
     *
     * <p>模板示例行就是这么写的（未启用的燃料列填 0）。对 0 判量级会把系统自己的
     * 示例判成非法，也会让「本期没用这种煤」无法表达。</p>
     */
    @Test
    @DisplayName("量级: 任一煤质键为 0 时通过（0 = 本期未用）")
    void testMagnitude_zeroValuesPass() {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("rawCoalNcv", "0");
        inputs.put("rawCoalCc", "0");
        inputs.put("briquetteNcv", "0");
        inputs.put("briquetteCc", "0");

        BigDecimal[] r = EmissionDataValidator.validateAndParse(
                payloadWithInputs(inputs), objectMapper);

        assertNotNull(r);
        assertEquals(0, new BigDecimal("250").compareTo(r[3]));
    }

    /**
     * 键缺失 = 该煤种未启用，必须放行（最小载荷只有原煤）。
     */
    @Test
    @DisplayName("量级: 煤质键缺失时通过（缺失 = 未启用该煤种）")
    void testMagnitude_missingKeysPass() {
        BigDecimal[] r = EmissionDataValidator.validateAndParse(
                singleKeyPayload("rawCoalNcv", "20908"), objectMapper);

        assertNotNull(r);
        assertEquals(0, new BigDecimal("250").compareTo(r[3]));
    }

    /**
     * 端点值（含端点）必须被接受，端点由窗口 ×1000 派生而非硬编码。
     *
     * <p>方向锁定：registry 窗口 {@code [5, 40]} ×1000 = {@code [5000, 40000]} kJ/kg，
     * <b>不是</b> {@code [0.005, 0.04]}。</p>
     */
    @Test
    @DisplayName("量级: 煤质键恰等于窗口上下界时通过（端点由窗口 ×1000 派生）")
    void testMagnitude_boundaryEndpointsPass() {
        assertMagnitudeAccepted("rawCoalNcv", plain(ncvMin()));
        assertMagnitudeAccepted("rawCoalNcv", plain(ncvMax()));
        assertMagnitudeAccepted("rawCoalCc", plain(ccMin()));
        assertMagnitudeAccepted("rawCoalCc", plain(ccMax()));
    }

    /**
     * 窗口外一格必须被拒绝 —— 这条与「端点通过」成对锁住换算方向。
     *
     * <p>如果实现误写成「值 ×1000 后与 [5, 40] 比」，那么合法值 5000 会变成
     * 5,000,000、20908 会变成 20,908,000，两者都被拒；端点用例会立刻变红。
     * 反过来，如果实现漏了上限（或写成值 ÷1000 后与窗口比但舍入放宽），
     * 这条用例会把越界值放行暴露出来。</p>
     */
    @Test
    @DisplayName("量级: 窗口外一格（4999/40001 kJ/kg、11.9/45.1 tC/TJ）被拒绝，端点被接受")
    void testMagnitude_justOutsideWindowRejected_endpointsAccepted() {
        // 端点合法（再次确认，与下面的越界形成对照）
        assertMagnitudeAccepted("rawCoalNcv", plain(ncvMin()));
        assertMagnitudeAccepted("rawCoalNcv", plain(ncvMax()));

        // NCV 越界一格
        assertMagnitudeRejected("rawCoalNcv", plain(ncvMin().subtract(BigDecimal.ONE)),
                "原煤低位发热量");
        assertMagnitudeRejected("rawCoalNcv", plain(ncvMax().add(BigDecimal.ONE)),
                "原煤低位发热量");

        // CC 越界一格
        BigDecimal step = new BigDecimal("0.1");
        assertMagnitudeAccepted("rawCoalCc", plain(ccMin()));
        assertMagnitudeAccepted("rawCoalCc", plain(ccMax()));
        assertMagnitudeRejected("rawCoalCc", plain(ccMin().subtract(step)),
                "原煤单位热值含碳量");
        assertMagnitudeRejected("rawCoalCc", plain(ccMax().add(step)),
                "原煤单位热值含碳量");
    }

    private void assertMagnitudeAccepted(String key, String value) {
        assertDoesNotThrow(() ->
                        EmissionDataValidator.validateAndParse(singleKeyPayload(key, value), objectMapper),
                key + " = " + value + " 应被接受（窗口端点/合法值）");
    }

    /**
     * 排放因子填极大值不得被量级校验拒绝。
     *
     * <p>回归锚：因子跨行业与跨区域波动极大，任何窄窗口都会误杀真实数据。
     * 量级检查只作用于国标煤质参数，不允许后续有人把范围扩到 emission_factor。</p>
     */
    @Test
    @DisplayName("量级: emission_factor 填极大值（100）不被量级校验拒绝")
    void testMagnitude_hugeEmissionFactorNotRejected() {
        String payload = "{\"scope1\":[{\"activity_data\":10.0,\"emission_factor\":100}]}";

        BigDecimal[] r = assertDoesNotThrow(() ->
                EmissionDataValidator.validateAndParse(payload, objectMapper));

        assertEquals(0, new BigDecimal("1000").compareTo(r[0]));
    }

    /**
     * 存量估算型载荷（无 nationalStandardInputs）行为与改动前完全一致。
     *
     * <p>期望值 362.00 是改动前的实测值（见 {@code testStructuredArrayPayload} 同构载荷）。</p>
     */
    @Test
    @DisplayName("量级: 存量估算型载荷（无 nationalStandardInputs）行为不变")
    void testMagnitude_legacyEstimatePayloadUnchanged() {
        String json = """
                {
                  "scope1": [
                    { "name": "燃煤锅炉", "activity_data": 100.0, "emission_factor": 2.5 }
                  ],
                  "scope2": [
                    { "name": "购入电网电力", "activity_data": 200.0, "emission_factor": 0.5 }
                  ],
                  "scope3": [
                    { "name": "商务差旅", "activity_data": 10.0, "emission_factor": 1.2 }
                  ]
                }
                """;

        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, objectMapper);

        assertEquals(new BigDecimal("250.00"), totals[0].setScale(2));
        assertEquals(new BigDecimal("100.00"), totals[1].setScale(2));
        assertEquals(new BigDecimal("12.00"), totals[2].setScale(2));
        assertEquals(new BigDecimal("362.00"), totals[3].setScale(2));
    }

    /**
     * 标量型载荷（电网/发电公式直传）行为与改动前完全一致。
     */
    @Test
    @DisplayName("量级: 标量型载荷（{\"scope1\":1000}）行为不变")
    void testMagnitude_scalarPayloadUnchanged() {
        BigDecimal[] totals = EmissionDataValidator.validateAndParse(
                "{\"scope1\":1000}", objectMapper);

        assertEquals(0, new BigDecimal("1000").compareTo(totals[0]));
        assertEquals(0, new BigDecimal("1000").compareTo(totals[3]));
    }

    /**
     * <b>同源断言</b>：validator 的接受/拒绝边界与 registry 的窗口逐值吻合。
     *
     * <p>这条用可执行代码证明「窗口只有一份常量」：如果 validator 里另有一份副本，
     * 只要两份值不一致，这里的越界/端点判定就会与 registry 推出的期望不符。
     * 它比源码行数 grep 更强 —— 本计划必然在两个文件里都出现相关标识符，
     * 文件级负向 grep 会自相矛盾（#429）。</p>
     */
    @Test
    @DisplayName("同源: validator 的边界与 TemplateFieldRegistry.powgenMagnitudeWindows() ×1000 逐值吻合")
    void testMagnitude_windowsShareSingleSourceWithRegistry() {
        Map<String, TemplateFieldRegistry.MagnitudeWindow> windows =
                TemplateFieldRegistry.powgenMagnitudeWindows();

        assertEquals(10, windows.size(), "共享窗口应恰好覆盖 10 个煤质键");

        for (Map.Entry<String, TemplateFieldRegistry.MagnitudeWindow> e : windows.entrySet()) {
            String key = e.getKey();
            BigDecimal min = e.getValue().min().multiply(CALIBER_FACTOR);
            BigDecimal max = e.getValue().max().multiply(CALIBER_FACTOR);

            // 端点（registry 值 ×1000）必须被 validator 接受
            assertMagnitudeAccepted(key, plain(min));
            assertMagnitudeAccepted(key, plain(max));

            // 窗口外一格（同口径）必须被拒绝
            assertMagnitudeRejected(key, plain(min.subtract(BigDecimal.ONE)), null);
            assertMagnitudeRejected(key, plain(max.add(BigDecimal.ONE)), null);
        }

        // 便捷访问器与表内值同源（防止访问器指向别的 key）
        assertEquals(0, windows.get("rawCoalNcv").min()
                .compareTo(TemplateFieldRegistry.coalNcvWindow().min()));
        assertEquals(0, windows.get("rawCoalCc").max()
                .compareTo(TemplateFieldRegistry.coalCcWindow().max()));
    }
}
