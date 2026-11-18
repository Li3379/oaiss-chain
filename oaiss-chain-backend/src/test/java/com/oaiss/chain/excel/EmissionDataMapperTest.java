package com.oaiss.chain.excel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGenerationCalculationResponse;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationResponse;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.service.PowerGenerationFormulaService;
import com.oaiss.chain.service.PowerGridFormulaService;
import com.oaiss.chain.service.UnitConversionService;
import com.oaiss.chain.util.EmissionDataValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EmissionDataMapper} 的对账测试。
 *
 * <p>核心不是「映射出一个 JSON」，而是「映射出的 JSON 被既有 validator 解析后，
 * 与公式响应在落库精度（scale 4）上逐位一致」。总量断言必须用
 * {@code compareTo == 0}，不能用 {@code equals} —— {@code 1.0} 与 {@code 1.00}
 * 在数值上相等，却是两个不同的 BigDecimal。</p>
 *
 * @author OAISS Team
 */
class EmissionDataMapperTest {

    private static final int SCALE = 4;
    private static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

    private ObjectMapper mapper;
    private UnitConversionService unitConversionService;
    private PowerGenerationFormulaService powerGenerationFormulaService;
    private PowerGridFormulaService powerGridFormulaService;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        unitConversionService = new UnitConversionService();
        powerGenerationFormulaService = new PowerGenerationFormulaService(unitConversionService);
        powerGridFormulaService = new PowerGridFormulaService();
    }

    // ==================== 发电：对账 ====================

    @Test
    @DisplayName("发电已知值：validator 四元组与公式响应在 scale 4 上逐位相等")
    void mapPowerGeneration_knownValues_reconcilesWithFormula() {
        PowerGenerationCalculationRequest request = fullPowerGenerationRequest();
        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);

        String json = EmissionDataMapper.mapPowerGeneration(
                request, response, mapper, new BigDecimal("45000"));

        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, mapper);
        assertScale4(response.getCombustionEmission(), totals[0], "scope1");
        assertScale4(response.getPurchasedElectricityEmission(), totals[1], "scope2");
        assertEquals(0, totals[2].compareTo(BigDecimal.ZERO), "scope3 恒为 0");
        assertScale4(response.getTotalEmission(), totals[3], "totalEmission");
    }

    @Test
    @DisplayName("大消耗量：相对容差放行百万级反乘误差（固定 0.0001 会误杀）")
    void mapPowerGeneration_largeFuelConsumption_usesRelativeTolerance() {
        // 刻意不用 1_000_000 这类 10 的整数幂：emission 只保留 4 位小数，
        // 除以 10 的幂时因子恰好可精确表示，反乘误差为 0，无法证明容差是相对项。
        // 1_234_567 是正常的大型燃煤机组量级，且会真实产生约 2.5e-4 的累计误差。
        BigDecimal fuelConsumption = new BigDecimal("1234567");
        PowerGenerationCalculationRequest request = new PowerGenerationCalculationRequest();
        request.setReportingYear(2024);
        request.setEnterpriseName("大型燃煤电厂");
        setAllFuels(request, fuelConsumption, new BigDecimal("20908"),
                new BigDecimal("27.84"), new BigDecimal("0.98"));

        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);
        assertEquals(5, response.getFuelDetails().size(), "五类燃料都应有明细");

        String json = EmissionDataMapper.mapPowerGeneration(request, response, mapper, null);
        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, mapper);

        BigDecimal difference = totals[3].subtract(response.getTotalEmission()).abs();
        BigDecimal tolerance = new BigDecimal("0.0001")
                .max(response.getTotalEmission().abs().multiply(new BigDecimal("1e-9")));

        assertTrue(difference.compareTo(new BigDecimal("0.0001")) > 0,
                "样本必须产生超过 0.0001 的累计误差，否则本用例无法证明容差是相对项；实际 " + difference);
        assertTrue(difference.compareTo(tolerance) <= 0,
                "相对容差应放行，实际差值 " + difference + "，容差 " + tolerance);
    }

    // ==================== 发电：结构 ====================

    @Test
    @DisplayName("scope1 是数组，且有消耗量的每种燃料一行")
    void mapPowerGeneration_scope1IsArrayWithOneRowPerFuel() throws Exception {
        PowerGenerationCalculationRequest request = fullPowerGenerationRequest();
        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);

        String json = EmissionDataMapper.mapPowerGeneration(request, response, mapper, null);
        JsonNode scope1 = mapper.readTree(json).get("scope1");

        assertTrue(scope1.isArray(), "scope1 必须是数组而不是标量");
        assertEquals(response.getFuelDetails().size(), scope1.size());
        assertEquals(1, scope1.size(), "本用例只有原煤有消耗量");
    }

    @Test
    @DisplayName("每个 scope 行只有 name / activity_data / emission_factor 三个键")
    void mapPowerGeneration_scopeRowsContainNoDeadEmissionField() throws Exception {
        PowerGenerationCalculationRequest request = fullPowerGenerationRequest();
        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);

        JsonNode scope1 = mapper.readTree(
                EmissionDataMapper.mapPowerGeneration(request, response, mapper, null)).get("scope1");
        JsonNode row = scope1.get(0);

        assertEquals(Set.of("name", "activity_data", "emission_factor"), fieldNames(row));
    }

    @Test
    @DisplayName("每行 activity × factor 与该燃料 emission 在 scale 4 上相等（审核员可手算）")
    void mapPowerGeneration_eachRowProductEqualsFuelEmission() throws Exception {
        PowerGenerationCalculationRequest request = fullPowerGenerationRequest();
        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);

        JsonNode scope1 = mapper.readTree(
                EmissionDataMapper.mapPowerGeneration(request, response, mapper, null)).get("scope1");

        assertEquals(response.getFuelDetails().size(), scope1.size());
        for (int i = 0; i < scope1.size(); i++) {
            BigDecimal activity = scope1.get(i).get("activity_data").decimalValue();
            BigDecimal factor = scope1.get(i).get("emission_factor").decimalValue();
            BigDecimal product = activity.multiply(factor).setScale(SCALE, ROUNDING);

            assertScale4(response.getFuelDetails().get(i).getEmission(), product,
                    "第 " + i + " 行 activity × factor");
        }
    }

    @Test
    @DisplayName("净购入电力 > 0 时 scope2 恰有一行「净购入电力」")
    void mapPowerGeneration_scope2ContainsNetPurchasedElectricity() throws Exception {
        PowerGenerationCalculationRequest request = fullPowerGenerationRequest();
        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);

        JsonNode scope2 = mapper.readTree(
                EmissionDataMapper.mapPowerGeneration(request, response, mapper, null)).get("scope2");

        assertEquals(1, scope2.size());
        assertEquals("净购入电力", scope2.get(0).get("name").asText());
        assertScale4(request.getPurchasedElectricity(),
                scope2.get(0).get("activity_data").decimalValue(), "scope2 activity");
    }

    @Test
    @DisplayName("纯自备电厂（净购入电量为 0）scope2 为空数组")
    void mapPowerGeneration_pureSelfGeneration_scope2IsEmpty() throws Exception {
        PowerGenerationCalculationRequest request = new PowerGenerationCalculationRequest();
        request.setReportingYear(2024);
        request.setEnterpriseName("自备电厂");
        request.setRawCoalFc(new BigDecimal("100"));
        request.setRawCoalNcv(new BigDecimal("20908"));
        request.setRawCoalCc(new BigDecimal("27.84"));
        request.setRawCoalOf(new BigDecimal("0.98"));

        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);
        JsonNode scope2 = mapper.readTree(
                EmissionDataMapper.mapPowerGeneration(request, response, mapper, null)).get("scope2");

        assertTrue(scope2.isArray());
        assertEquals(0, scope2.size());
    }

    @Test
    @DisplayName("nationalStandardInputs 含 12 个必现键，且数值是 request 原值")
    void mapPowerGeneration_nationalStandardInputsContainsRequiredKeys() throws Exception {
        PowerGenerationCalculationRequest request = fullPowerGenerationRequest();
        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);

        JsonNode inputs = mapper.readTree(EmissionDataMapper.mapPowerGeneration(
                request, response, mapper, new BigDecimal("45000"))).get("nationalStandardInputs");

        Set<String> required = Set.of(
                "rawCoalFc", "rawCoalNcv", "rawCoalCc", "rawCoalOf",
                "carbonateConsumed", "desulfEmissionFactor", "desulfConversionRate",
                "purchasedElectricity", "electricityEmissionFactor",
                "reportingYear", "enterpriseName", "templateType");
        assertTrue(fieldNames(inputs).containsAll(required),
                "nationalStandardInputs 缺键: " + required + "，实际 " + fieldNames(inputs));

        // 抽 5 个字段断言「写的是 request 原值」——不是 fuelDetails 的展示值。
        assertDecimal("10000", inputs.get("rawCoalFc"), "原煤消耗量");
        assertDecimal("20908", inputs.get("rawCoalNcv"), "原煤低位发热量");
        assertDecimal("27.84", inputs.get("rawCoalCc"), "原煤含碳量");
        assertDecimal("0.98", inputs.get("rawCoalOf"), "原煤碳氧化率");
        assertDecimal("5000", inputs.get("purchasedElectricity"), "净购入电量");
        assertEquals("POWGEN_25", inputs.get("templateType").asText());
    }

    @Test
    @DisplayName("最小输入：空值字段不写，键集是具名集合而非计数公式")
    void mapPowerGeneration_minimalInputs_exactKeySet() throws Exception {
        PowerGenerationCalculationRequest request = new PowerGenerationCalculationRequest();
        request.setReportingYear(2024);
        request.setEnterpriseName("最小用例企业");
        request.setRawCoalFc(new BigDecimal("100"));
        request.setRawCoalNcv(new BigDecimal("20908"));
        request.setRawCoalCc(new BigDecimal("27.84"));
        request.setRawCoalOf(new BigDecimal("0.98"));

        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);
        JsonNode inputs = mapper.readTree(EmissionDataMapper.mapPowerGeneration(
                request, response, mapper, new BigDecimal("45000"))).get("nationalStandardInputs");

        // 4 个原煤字段 + reportingYear + enterpriseName + templateType + outputQuantity。
        // 计划原文写「那 7 个 + templateType + outputQuantity」，但 outputQuantity 已被计入
        // 「3 个必填项」时会被重复计数；空值不写的规则下，本用例的真实键集就是这 8 个。
        assertEquals(Set.of(
                "rawCoalFc", "rawCoalNcv", "rawCoalCc", "rawCoalOf",
                "reportingYear", "enterpriseName", "templateType", "outputQuantity"),
                fieldNames(inputs));
    }

    @Test
    @DisplayName("守卫：手工放大某行因子后，自检抛 CarbonException(3002)")
    void mapPowerGeneration_tamperedFactor_selfCheckThrows() throws Exception {
        PowerGenerationCalculationRequest request = fullPowerGenerationRequest();
        PowerGenerationCalculationResponse response = powerGenerationFormulaService.calculate(request);

        String json = EmissionDataMapper.mapPowerGeneration(request, response, mapper, null);
        ObjectNode root = (ObjectNode) mapper.readTree(json);
        ObjectNode firstLine = (ObjectNode) root.get("scope1").get(0);
        BigDecimal factor = firstLine.get("emission_factor").decimalValue();
        firstLine.put("emission_factor",
                factor.multiply(new BigDecimal("1.01")).setScale(10, ROUNDING));

        String tampered = mapper.writeValueAsString(root);
        CarbonException exception = assertThrows(CarbonException.class,
                () -> EmissionDataMapper.selfCheckTotals(tampered, response.getTotalEmission(), mapper));

        assertEquals(3002, exception.getCode(), "应为 CARBON_CALCULATION_FAILED");
        assertNotNull(exception.getMessage());
    }

    // ==================== 电网 ====================

    @Test
    @DisplayName("电网已知值：validator 四元组与公式响应在 scale 4 上逐位相等")
    void mapPowerGrid_knownValues_reconcilesWithFormula() {
        PowerGridCalculationRequest request = powerGridRequest();
        PowerGridCalculationResponse response = powerGridFormulaService.calculate(request);

        String json = EmissionDataMapper.mapPowerGrid(
                request, response, mapper, new BigDecimal("42000"));

        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, mapper);
        assertEquals(0, totals[0].compareTo(BigDecimal.ZERO), "电网 scope1 恒为 0");
        assertEquals(0, totals[1].compareTo(BigDecimal.ZERO), "importedEmission 恒为 0");
        assertEquals(0, totals[2].compareTo(BigDecimal.ZERO), "电网 scope3 恒为 0");
        assertScale4(response.getTotalEmission(), totals[3], "totalEmission");
    }

    @Test
    @DisplayName("电网 JSON 顶层键集恰为六个既有口径键")
    void mapPowerGrid_topLevelKeySetIsExact() throws Exception {
        PowerGridCalculationRequest request = powerGridRequest();
        PowerGridCalculationResponse response = powerGridFormulaService.calculate(request);

        JsonNode root = mapper.readTree(
                EmissionDataMapper.mapPowerGrid(request, response, mapper, new BigDecimal("42000")));

        assertEquals(Set.of("scope1", "scope2", "transmissionLoss", "sf6",
                "totalEmission", "nationalStandardInputs"), fieldNames(root));
    }

    @Test
    @DisplayName("净电量为负：总量只含 SF6，且负值标志不进 emissionData")
    void mapPowerGrid_negativeNetElectricity_totalIsSf6Only() {
        PowerGridCalculationRequest request = powerGridRequest();
        request.setGenerationVolume(BigDecimal.ZERO);
        request.setSoldElectricity(new BigDecimal("1000"));

        PowerGridCalculationResponse response = powerGridFormulaService.calculate(request);
        assertTrue(response.getNetElectricityNegative(), "该输入应触发净电量为负");

        String json = EmissionDataMapper.mapPowerGrid(request, response, mapper, null);
        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, mapper);

        assertEquals(0, totals[3].compareTo(response.getSf6Emission()),
                "净电量钳制为 0 后，总量应只剩 SF6 泄漏排放");
        assertScale4(response.getTotalEmission(), totals[3], "totalEmission");
    }

    @Test
    @DisplayName("电网 nationalStandardInputs 的 templateType 为 POWERGRID_9")
    void mapPowerGrid_nationalStandardInputsTemplateType() throws Exception {
        PowerGridCalculationRequest request = powerGridRequest();
        PowerGridCalculationResponse response = powerGridFormulaService.calculate(request);

        JsonNode inputs = mapper.readTree(EmissionDataMapper.mapPowerGrid(
                request, response, mapper, new BigDecimal("42000"))).get("nationalStandardInputs");

        assertEquals("POWERGRID_9", inputs.get("templateType").asText());
        assertTrue(fieldNames(inputs).containsAll(Set.of(
                "gridEmissionFactor", "generationVolume", "importedElectricity",
                "exportedElectricity", "soldElectricity", "recCapacity", "recRecovery",
                "repCapacity", "repRecovery", "reportingYear", "enterpriseName")));
        assertFalse(inputs.has("transmissionVolume"), "废弃字段不应进存证 JSON");
    }

    // ==================== 测试夹具 ====================

    private PowerGenerationCalculationRequest fullPowerGenerationRequest() {
        PowerGenerationCalculationRequest request = new PowerGenerationCalculationRequest();
        request.setReportingYear(2024);
        request.setEnterpriseName("测试发电企业");
        request.setRawCoalFc(new BigDecimal("10000"));
        request.setRawCoalNcv(new BigDecimal("20908"));
        request.setRawCoalCc(new BigDecimal("27.84"));
        request.setRawCoalOf(new BigDecimal("0.98"));
        request.setCarbonateConsumed(new BigDecimal("120"));
        request.setDesulfEmissionFactor(new BigDecimal("0.44"));
        request.setDesulfConversionRate(new BigDecimal("0.95"));
        request.setPurchasedElectricity(new BigDecimal("5000"));
        request.setElectricityEmissionFactor(new BigDecimal("0.5703"));
        return request;
    }

    private void setAllFuels(PowerGenerationCalculationRequest request, BigDecimal fc,
                             BigDecimal ncv, BigDecimal cc, BigDecimal of) {
        request.setRawCoalFc(fc);
        request.setRawCoalNcv(ncv);
        request.setRawCoalCc(cc);
        request.setRawCoalOf(of);
        request.setCleanedCoalFc(fc);
        request.setCleanedCoalNcv(ncv);
        request.setCleanedCoalCc(cc);
        request.setCleanedCoalOf(of);
        request.setOtherWashedCoalFc(fc);
        request.setOtherWashedCoalNcv(ncv);
        request.setOtherWashedCoalCc(cc);
        request.setOtherWashedCoalOf(of);
        request.setBriquetteFc(fc);
        request.setBriquetteNcv(ncv);
        request.setBriquetteCc(cc);
        request.setBriquetteOf(of);
        request.setOtherCoalFc(fc);
        request.setOtherCoalNcv(ncv);
        request.setOtherCoalCc(cc);
        request.setOtherCoalOf(of);
    }

    private PowerGridCalculationRequest powerGridRequest() {
        PowerGridCalculationRequest request = new PowerGridCalculationRequest();
        request.setReportingYear(2024);
        request.setEnterpriseName("测试电网企业");
        request.setGenerationVolume(new BigDecimal("42000"));
        request.setImportedElectricity(BigDecimal.ZERO);
        request.setExportedElectricity(BigDecimal.ZERO);
        request.setSoldElectricity(new BigDecimal("36000"));
        request.setGridEmissionFactor(new BigDecimal("0.5703"));
        request.setRecCapacity(BigDecimal.ZERO);
        request.setRecRecovery(BigDecimal.ZERO);
        request.setRepCapacity(new BigDecimal("30"));
        request.setRepRecovery(BigDecimal.ZERO);
        return request;
    }

    private static void assertScale4(BigDecimal expected, BigDecimal actual, String label) {
        BigDecimal normalizedExpected = expected.setScale(SCALE, ROUNDING);
        BigDecimal normalizedActual = actual.setScale(SCALE, ROUNDING);
        assertEquals(0, normalizedExpected.compareTo(normalizedActual),
                label + " 不一致: expected=" + normalizedExpected + ", actual=" + normalizedActual);
    }

    private static void assertDecimal(String expected, JsonNode actual, String label) {
        assertNotNull(actual, label + " 缺失");
        assertEquals(0, new BigDecimal(expected).compareTo(actual.decimalValue()),
                label + " 应为 " + expected + "，实际 " + actual);
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}