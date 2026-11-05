package com.oaiss.chain.excel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGenerationCalculationResponse;
import com.oaiss.chain.dto.PowerGenerationCalculationResponse.FuelEmissionDetail;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationResponse;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.util.EmissionDataValidator;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 公式响应 → {@code emissionData} JSON 的映射器。
 *
 * <p><b>目标：</b>模板导入算出的排放量必须同时满足三件事 —— 被既有
 * {@link EmissionDataValidator} 接受、被审核员按化验单手算复核、被链上快照完整存证。
 * 因此映射结果不是「把总量抄一份」，而是「可展开的明细行 + 原始国标参数 + 由 validator
 * 亲算出的总量」。</p>
 *
 * <p><b>精度契约（本类最关键的一条）：</b>公式服务对每种燃料算完即
 * {@code setScale(4, HALF_UP)}，validator 则对每行做 {@code activity × factor} 的精确乘法。
 * 两者因此不可能在所有输入上逐位相同。处理方式：</p>
 * <ol>
 *   <li>每行 {@code emission_factor = 该燃料 emission ÷ fc}（{@code scale = 10}），
 *       保证审核员能用「吨 × 吨CO2/吨」直接复核；</li>
 *   <li>JSON 的 {@code totalEmission} <b>不抄公式响应</b>，而是交给
 *       {@link EmissionDataValidator#validateAndParse} 对同一段 JSON 重算后写入 ——
 *       这样「预览看到的总量」与「落库后 createReport 算出的总量」不可能不一致；</li>
 *   <li>容差是<b>相对容差</b>：{@code max(0.0001, formulaTotal × 1e-9)}。
 *       固定 0.0001 会误杀百万级燃煤电厂（因子取 10 位小数后单燃料反乘误差
 *       ≤ {@code fc × 5e-11}，5 种燃料累计可超过 1e-4），而相对项在
 *       {@code total ≈ 1.3e7 tCO2} 时给出约 0.013 的余量。</li>
 * </ol>
 *
 * <p><b>scope 行不写 {@code emission}：</b>validator 的 {@code calculateScopeTotal}
 * 在 {@code activity_data}/{@code emission_factor} 存在时只走乘法分支，{@code emission}
 * 是死字段；写它只会让审核员误以为存在两套口径。</p>
 *
 * <p><b>状态：</b>纯静态、无状态、不落库、不碰 HTTP。</p>
 *
 * @author OAISS Team
 */
public final class EmissionDataMapper {

    /** 综合排放因子的小数位：10 位保证「吨 × 因子」反乘误差在 1e-4 t 量级以内。 */
    private static final int FACTOR_SCALE = 10;

    /** 因子舍入方式与公式服务的最终精度一致。 */
    private static final RoundingMode FACTOR_ROUNDING = RoundingMode.HALF_UP;

    /** 容差绝对下限：常规企业规模下 1e-4 tCO2 已无实际意义。 */
    private static final BigDecimal ABSOLUTE_TOLERANCE = new BigDecimal("0.0001");

    /** 容差相对项：覆盖超大型企业的反乘累计误差。 */
    private static final BigDecimal RELATIVE_TOLERANCE = new BigDecimal("1e-9");

    /** 发电模板类型代码（D-01 国标 25 参）。 */
    private static final String TEMPLATE_POWGEN = "POWGEN_25";

    /** 电网模板类型代码（D-01 国标 9 参）。 */
    private static final String TEMPLATE_POWERGRID = "POWERGRID_9";

    /** 净购入电力的展示名（与前端结构化编辑器同口径）。 */
    private static final String NET_PURCHASED_ELECTRICITY = "净购入电力";

    private EmissionDataMapper() {
        // 纯静态工具，禁止实例化
    }

    /**
     * 发电模板：公式响应 → emissionData JSON。
     *
     * @param request        模板解析出的 25 参请求（原始国标口径）
     * @param response       公式服务计算结果
     * @param mapper         Jackson 映射器（由调用方传入 Spring 配置过的实例）
     * @param outputQuantity 配额发放用的发电量（可为 {@code null}，为空时不写入）
     * @return 可被 {@link EmissionDataValidator#validateAndParse} 接受并落库的 JSON 字符串
     */
    public static String mapPowerGeneration(PowerGenerationCalculationRequest request,
                                            PowerGenerationCalculationResponse response,
                                            ObjectMapper mapper,
                                            BigDecimal outputQuantity) {
        ObjectNode root = mapper.createObjectNode();

        ArrayNode scope1 = root.putArray("scope1");
        if (response.getFuelDetails() != null) {
            for (FuelEmissionDetail detail : response.getFuelDetails()) {
                // fuelDetails 只包含 fc > 0 的燃料；这里的判空是防御性守卫，
                // 避免异常响应导致除零。
                if (detail.getFuelConsumption() == null
                        || detail.getFuelConsumption().compareTo(BigDecimal.ZERO) <= 0
                        || detail.getEmission() == null) {
                    continue;
                }
                ObjectNode line = scope1.addObject();
                line.put("name", detail.getFuelType());
                line.put("activity_data", detail.getFuelConsumption());
                // 只写 activity_data 与 emission_factor 两个核算键。
                line.put("emission_factor", detail.getEmission()
                        .divide(detail.getFuelConsumption(), FACTOR_SCALE, FACTOR_ROUNDING));
            }
        }

        ArrayNode scope2 = root.putArray("scope2");
        if (positive(response.getPurchasedElectricityEmission())) {
            ObjectNode line = scope2.addObject();
            line.put("name", NET_PURCHASED_ELECTRICITY);
            line.put("activity_data", nz(request.getPurchasedElectricity()));
            line.put("emission_factor", nz(request.getElectricityEmissionFactor()));
        }

        root.put("desulf", nz(response.getDesulfurizationEmission()));

        fillPowerGenerationInputs(root, request, outputQuantity);
        return finish(root, response.getTotalEmission(), mapper);
    }

    /**
     * 电网模板：公式响应 → emissionData JSON。
     *
     * <p>顶层键严格沿用 {@code CarbonFormulaCalculator.vue:546-552} 的既有口径：
     * {@code scope1} / {@code scope2} / {@code transmissionLoss} / {@code sf6} /
     * {@code totalEmission}。{@code transmissionLoss} 不改名为 scope2 —— 改键会让
     * 存量报告的构成清单与新报告口径分裂。</p>
     *
     * <p>「净电量为负」只是预览提示，不属于核算数据，因此不写入本 JSON；
     * 它由 {@code TemplatePreviewResponse} 顶层字段承载。</p>
     *
     * @param request        模板解析出的 9 参请求
     * @param response       公式服务计算结果
     * @param mapper         Jackson 映射器
     * @param outputQuantity 配额发放用的发电量（可为 {@code null}）
     * @return 可被 {@link EmissionDataValidator#validateAndParse} 接受并落库的 JSON 字符串
     */
    public static String mapPowerGrid(PowerGridCalculationRequest request,
                                      PowerGridCalculationResponse response,
                                      ObjectMapper mapper,
                                      BigDecimal outputQuantity) {
        ObjectNode root = mapper.createObjectNode();

        root.put("scope1", 0);
        BigDecimal importedEmission = nz(response.getImportedEmission());
        root.put("scope2", importedEmission);
        root.put("transmissionLoss", nz(response.getTransmissionLossEmission()));
        root.put("sf6", nz(response.getSf6Emission()));

        fillPowerGridInputs(root, request, outputQuantity);
        return finish(root, response.getTotalEmission(), mapper);
    }

    /**
     * 自检：把映射结果交给既有 validator 重算，并与公式总量在相对容差内比对。
     *
     * <p>两个模板共用本方法，禁止任何出口另写一套容差逻辑。校验失败抛
     * {@link CarbonException#calculationFailed}：<b>宁可报错，不可静默分裂</b>。</p>
     *
     * <p>包内可见（非 public）：仅 {@link EmissionDataMapper} 与同包测试使用，
     * 不对外暴露「可以单独跑一次校验」的错觉。</p>
     *
     * @param json         已序列化的 emissionData（尚未写入 totalEmission）
     * @param formulaTotal 公式服务给出的总量
     * @param mapper       Jackson 映射器
     * @return validator 重算出的总量（调用方据此写回 totalEmission）
     */
    static BigDecimal selfCheckTotals(String json, BigDecimal formulaTotal, ObjectMapper mapper) {
        BigDecimal[] totals = EmissionDataValidator.validateAndParse(json, mapper);
        BigDecimal validatorTotal = totals[3];
        BigDecimal expected = formulaTotal == null ? BigDecimal.ZERO : formulaTotal;

        BigDecimal tolerance = ABSOLUTE_TOLERANCE.max(expected.abs().multiply(RELATIVE_TOLERANCE));
        BigDecimal difference = validatorTotal.subtract(expected).abs();

        if (difference.compareTo(tolerance) > 0) {
            throw CarbonException.calculationFailed(
                    "导入映射的明细合计与公式总量不一致: 明细合计=" + validatorTotal
                            + ", 公式总量=" + expected + ", 允许误差=" + tolerance);
        }
        return validatorTotal;
    }

    /**
     * 序列化 → 自检 → 写回 validator 总量 → 再序列化。
     *
     * <p>{@code totalEmission} 取自 validator 对同一段 JSON 的计算结果，而不是抄公式响应 ——
     * 落库时 {@code CarbonService.createReport} 会再解析这段 JSON 重算四列，
     * 两次结果因此逐位一致。</p>
     */
    private static String finish(ObjectNode root, BigDecimal formulaTotal, ObjectMapper mapper) {
        try {
            String preliminary = mapper.writeValueAsString(root);
            BigDecimal validatorTotal = selfCheckTotals(preliminary, formulaTotal, mapper);
            root.put("totalEmission", validatorTotal);
            return mapper.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "导入映射结果序列化失败", e);
        }
    }

    private static void fillPowerGenerationInputs(ObjectNode root,
                                                  PowerGenerationCalculationRequest request,
                                                  BigDecimal outputQuantity) {
        ObjectNode inputs = root.putObject("nationalStandardInputs");
        inputs.put("templateType", TEMPLATE_POWGEN);

        // 五个燃料组：一律写 request 的原值（kJ/kg、tC/TJ），不从 fuelDetails 反推。
        // fuelDetails 的 netCalorificValue/carbonContent 注释写的是计算口径，
        // 值却是国标口径 —— 把展示层的错注释当成数据契约会让审核员复算时错 1000 倍。
        putDecimal(inputs, "rawCoalFc", request.getRawCoalFc());
        putDecimal(inputs, "rawCoalNcv", request.getRawCoalNcv());
        putDecimal(inputs, "rawCoalCc", request.getRawCoalCc());
        putDecimal(inputs, "rawCoalOf", request.getRawCoalOf());

        putDecimal(inputs, "cleanedCoalFc", request.getCleanedCoalFc());
        putDecimal(inputs, "cleanedCoalNcv", request.getCleanedCoalNcv());
        putDecimal(inputs, "cleanedCoalCc", request.getCleanedCoalCc());
        putDecimal(inputs, "cleanedCoalOf", request.getCleanedCoalOf());

        putDecimal(inputs, "otherWashedCoalFc", request.getOtherWashedCoalFc());
        putDecimal(inputs, "otherWashedCoalNcv", request.getOtherWashedCoalNcv());
        putDecimal(inputs, "otherWashedCoalCc", request.getOtherWashedCoalCc());
        putDecimal(inputs, "otherWashedCoalOf", request.getOtherWashedCoalOf());

        putDecimal(inputs, "briquetteFc", request.getBriquetteFc());
        putDecimal(inputs, "briquetteNcv", request.getBriquetteNcv());
        putDecimal(inputs, "briquetteCc", request.getBriquetteCc());
        putDecimal(inputs, "briquetteOf", request.getBriquetteOf());

        putDecimal(inputs, "otherCoalFc", request.getOtherCoalFc());
        putDecimal(inputs, "otherCoalNcv", request.getOtherCoalNcv());
        putDecimal(inputs, "otherCoalCc", request.getOtherCoalCc());
        putDecimal(inputs, "otherCoalOf", request.getOtherCoalOf());

        putDecimal(inputs, "carbonateConsumed", request.getCarbonateConsumed());
        putDecimal(inputs, "desulfEmissionFactor", request.getDesulfEmissionFactor());
        putDecimal(inputs, "desulfConversionRate", request.getDesulfConversionRate());
        putDecimal(inputs, "purchasedElectricity", request.getPurchasedElectricity());
        putDecimal(inputs, "electricityEmissionFactor", request.getElectricityEmissionFactor());

        putInteger(inputs, "reportingYear", request.getReportingYear());
        putText(inputs, "enterpriseName", request.getEnterpriseName());
        putDecimal(inputs, "outputQuantity", outputQuantity);
    }

    private static void fillPowerGridInputs(ObjectNode root,
                                            PowerGridCalculationRequest request,
                                            BigDecimal outputQuantity) {
        ObjectNode inputs = root.putObject("nationalStandardInputs");
        inputs.put("templateType", TEMPLATE_POWERGRID);

        // 只写公式实际读取的 9 个数值字段：transmissionVolume / lineLossRate 已废弃，
        // importEmissionFactor 服务从不读取 —— 写进去等于给审核员制造「填了却无效」的假象。
        putDecimal(inputs, "gridEmissionFactor", request.getGridEmissionFactor());
        putDecimal(inputs, "generationVolume", request.getGenerationVolume());
        putDecimal(inputs, "importedElectricity", request.getImportedElectricity());
        putDecimal(inputs, "exportedElectricity", request.getExportedElectricity());
        putDecimal(inputs, "soldElectricity", request.getSoldElectricity());
        putDecimal(inputs, "recCapacity", request.getRecCapacity());
        putDecimal(inputs, "recRecovery", request.getRecRecovery());
        putDecimal(inputs, "repCapacity", request.getRepCapacity());
        putDecimal(inputs, "repRecovery", request.getRepRecovery());

        putInteger(inputs, "reportingYear", request.getReportingYear());
        putText(inputs, "enterpriseName", request.getEnterpriseName());
        putDecimal(inputs, "outputQuantity", outputQuantity);
    }

    /** 空值字段不写：让 JSON 不出现 null，也让键集断言能明确表达「哪些列被填了」。 */
    private static void putDecimal(ObjectNode node, String key, BigDecimal value) {
        if (value != null) {
            node.put(key, value);
        }
    }

    private static void putInteger(ObjectNode node, String key, Integer value) {
        if (value != null) {
            node.put(key, value);
        }
    }

    private static void putText(ObjectNode node, String key, String value) {
        if (value != null && !value.isBlank()) {
            node.put(key, value);
        }
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.compareTo(BigDecimal.ZERO) > 0;
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}