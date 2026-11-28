package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGenerationCalculationResponse;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationResponse;
import com.oaiss.chain.dto.TemplatePreviewResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.excel.EmissionDataMapper;
import com.oaiss.chain.excel.ImportFileGuard;
import com.oaiss.chain.excel.TemplateDetector;
import com.oaiss.chain.excel.TemplateField;
import com.oaiss.chain.excel.TemplateFieldRegistry;
import com.oaiss.chain.excel.TemplateGenerator;
import com.oaiss.chain.excel.TemplateParseResult;
import com.oaiss.chain.excel.TemplateParser;
import com.oaiss.chain.excel.TemplateType;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.EmissionDataValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模板驱动填报的编排服务：安检 → 识别 → 解析 → 计算 → 映射 → 预览体。
 *
 * <p><b>预览路径不落库、无状态、不加 {@code @Transactional}。</b>它只回答两个问题：
 * 「这份 Excel 填对了吗」与「填对的话会算出多少排放、落库会长什么样」。
 * 企业确认后的落库走既有 {@code POST /carbon/reports}（D-04），
 * 本服务<b>不持有任何 Repository 依赖</b> —— 预览路径若开始写库，
 * 「预览显示 A、落库变成 B」的风险面会立刻扩大到整条会话。</p>
 *
 * <p><b>为什么直接注入公式服务而不走 HTTP：</b>自调用 {@code /carbon/calculate/*}
 * 会引入三重噪音 —— 方法级鉴权、HTTP 超时、请求/响应序列化；而两边算的是同一套纯函数，
 * 直接调用还能让异常类型与精度契约保持原样。</p>
 *
 * <p><b>为什么注入 {@link UnitConversionService}：</b>解析器的煤质参数单位量级检查
 * （REQ-R2-02 的 10 列窗口）要求把模板口径换算成内部口径。该服务必须由这里传入，
 * 否则 {@code TemplateParser.parse} 会拒绝解析（三参签名不允许自造实例）。</p>
 *
 * <p><b>可观测性：</b>09-05 的导入端点会用 {@code @AuditLog(recordParams = false)}
 * 避免序列化 {@code MultipartFile}，因此本服务的 {@code log.info}（文件名 / 类型 / 行数 /
 * 错误数）是这条链路唯一的常规观测点。</p>
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CarbonTemplateService {

    /** 发电模板类型代码。 */
    private static final String TEMPLATE_POWGEN = "POWGEN_25";

    /** 电网模板类型代码。 */
    private static final String TEMPLATE_POWERGRID = "POWERGRID_9";

    /** 导入路径的核算方法后缀，用于与表单路径区分来源。 */
    private static final String IMPORT_METHOD_SUFFIX = "（导入）";

    /**
     * 派生标题的长度上限，与 {@code CarbonReportRequest.title} 的
     * {@code @Size(max = 200)} 保持同值。两处必须一起改——只改一边会让
     * 「预览通过、落库 400」的裂缝重新出现。
     */
    private static final int TITLE_MAX_LENGTH = 200;

    /**
     * 日志里记录的文件名最大长度。
     *
     * <p>文件名来自客户端且无长度上限，直接记录会让一条超长名字把日志刷屏。
     * 120 足够容纳正常模板名（含版本后缀与日期），超出部分截断。</p>
     */
    private static final int LOG_FILENAME_MAX_LENGTH = 120;

    private final PowerGenerationFormulaService powerGenerationFormulaService;
    private final PowerGridFormulaService powerGridFormulaService;
    private final UnitConversionService unitConversionService;
    private final ObjectMapper objectMapper;
    private final CarbonReportRepository carbonReportRepository;
    private final EnterpriseRepository enterpriseRepository;

    /**
     * 非模板填报的报告请求导出时给出的显式拒绝文案。
     *
     * <p><b>2026-11-28 更正（RV-05）：</b>原句是「本报告未使用国标参数模板」，
     * 对**精确核算 / 估算器填报的存量报告**是半句假话——那些报告确实用了 25 项国标参数，
     * 只是不是通过模板填报的（缺 {@code templateType} 标记）。真实原因是「没有模板类型标记」，
     * 不是「没用国标参数」。同时原句没给替代路径，用户会以为数据丢了。</p>
     */
    static final String MSG_NO_NATIONAL_TEMPLATE =
            "该报告不是通过国标参数模板填报的，无法导出为国标核算参数表；如需归档，请使用报告详情页的打印 / 导出 PDF";

    /**
     * 导出指定报告的标准国标 Excel 模板（带参填报模板）。
     *
     * <p>企业用户只能导出属于自己企业的报告；审核员、管理员、第三方监管机构可导出任意报告。</p>
     *
     * <p><b>两数报告显式拒绝（REQ-S5-01 / T-21-01）：</b>报告若没有
     * {@code nationalStandardInputs.templateType}（两数报告只有 {@code scope1} / {@code scope2}
     * 与电网因子三要素），本方法抛出 3003 而<b>不</b>生成一张 25 参全空的模板。
     * 空模板一旦被重新导入会被解析器判为合法并重算成 {@code totalEmission = 0}，
     * 那是不可逆的归档清零；宁可返还 400 并指向页面已有的打印 / 导出 PDF 入口。</p>
     *
     * @param currentUser 当前登录用户
     * @param reportId    报告 ID
     * @return 填充了报告真实核算参数的 xlsx 字节流
     * @throws CarbonException 报告不存在（3001）、非国标模板报告拒绝导出（3003）
     */
    @Transactional(readOnly = true)
    public byte[] exportReportExcel(JwtUserDetails currentUser, Long reportId) {
        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> CarbonException.reportNotFound(reportId));

        // 企业权限所有权校验（防止水平越权，per T-10-01）—— 必须先于模板判定，
        // 否则跨企业请求会因「无模板」拿到 3003 而看不出其实是越权被拒。
        assertEnterpriseOwnsReport(currentUser, report, "无权导出其他企业的碳报告");

        TemplateType type = determineTemplateType(report);
        if (type == null) {
            // 无国标参数模板：直接阻断，绝不进入 extractReportFieldValues / TemplateGenerator。
            log.info("Export report Excel rejected (no national standard template): reportId={}", reportId);
            throw CarbonException.dataFormatError(MSG_NO_NATIONAL_TEMPLATE);
        }
        Map<String, Object> values = extractReportFieldValues(report, type);
        log.info("Export report Excel: reportId={}, type={}", reportId, type);
        return TemplateGenerator.generateWithData(type, values);
    }

    /**
     * 执行企业数据所有权隔离校验。
     */
    private void assertEnterpriseOwnsReport(JwtUserDetails currentUser, CarbonReport report, String denyMessage) {
        List<String> roles = currentUser == null ? null : currentUser.getRoles();
        boolean enterpriseOnly = roles != null
                && (roles.contains("ENTERPRISE") || roles.contains("ROLE_ENTERPRISE"))
                && !roles.contains("ADMIN")
                && !roles.contains("ROLE_ADMIN");
        if (!enterpriseOnly) {
            return;
        }
        Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> AuthorizationException.permissionDenied("当前用户未关联企业"));
        if (!enterprise.getId().equals(report.getEnterpriseId())) {
            throw new AuthorizationException(denyMessage);
        }
    }

    /**
     * 判定报告采用的模板类型；非国标模板报告返回 {@code null}。
     *
     * <p><b>为什么返回 null 而不是兜底 {@code POWGEN_25}：</b>历史实现在找不到
     * {@code templateType} 时无条件 {@code return TemplateType.POWGEN_25}，于是两数报告
     * （{@code emissionData} 里只有 {@code scope1} / {@code scope2} 与电网因子三要素，
     * 没有 {@code templateType}）会被当成发电 25 参报告导出 —— 25 项参数一个也提取不到，
     * 得到的是一张「表头齐全、数据全空」的表格。这张表可再导入，且因数值列全部
     * {@code required=false} 而被判为合法，重算得 {@code totalEmission = 0}，
     * 把真实排放静默清零（REQ-S5-01 的根因）。</p>
     *
     * <p>未识别的情形一律返回 {@code null}（空载荷、无 {@code nationalStandardInputs}、
     * 子节点缺 {@code templateType}、{@code templateType} 为空串）。只有<b>显式声明</b>且
     * 可被 {@link TemplateType#fromCode} 识别时才返回枚举；非法取值仍照旧抛 3003 ——
     * 「声明了但不认识」与「没声明」是两件事，前者是数据损坏，必须报错。
     * 因此 {@code fromCode} 刻意放在 try 之外调用：它的 3003 不能被下面的
     * 「解析失败 → 当作非国标报告」兜底吞掉，否则会把「模板类型写错」误报成「没用国标模板」。</p>
     */
    private TemplateType determineTemplateType(CarbonReport report) {
        String emissionData = report.getEmissionData();
        String typeCode = null;
        if (emissionData != null && !emissionData.isBlank()) {
            try {
                JsonNode root = objectMapper.readTree(emissionData);
                if (root != null && root.isObject() && root.has("nationalStandardInputs")) {
                    JsonNode inputs = root.get("nationalStandardInputs");
                    if (inputs != null && inputs.isObject() && inputs.hasNonNull("templateType")) {
                        String raw = inputs.get("templateType").asText();
                        if (raw != null && !raw.isBlank()) {
                            typeCode = raw;
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to parse templateType from emissionData for report {}: {}", report.getId(), e.getMessage());
            }
        }
        return typeCode == null ? null : TemplateType.fromCode(typeCode);
    }

    /**
     * 从 emissionData JSON 提取国标参数 Map（若包含 nationalStandardInputs 则解出其输入项，若为传统报告则组装基础元数据）。
     */
    private Map<String, Object> extractReportFieldValues(CarbonReport report, TemplateType type) {
        Map<String, Object> values = new LinkedHashMap<>();
        String emissionData = report.getEmissionData();
        if (emissionData != null && !emissionData.isBlank()) {
            try {
                JsonNode root = objectMapper.readTree(emissionData);
                if (root.has("nationalStandardInputs")) {
                    JsonNode inputs = root.get("nationalStandardInputs");
                    List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
                    for (TemplateField field : fields) {
                        String key = field.key();
                        if (inputs.has(key)) {
                            JsonNode valNode = inputs.get(key);
                            if (valNode.isNumber()) {
                                values.put(key, valNode.numberValue());
                            } else if (valNode.isTextual()) {
                                values.put(key, valNode.asText());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to parse nationalStandardInputs for report {}: {}", report.getId(), e.getMessage());
            }
        }

        // 补齐元数据
        if (values.get("reportingYear") == null) {
            if (report.getPeriodYear() != null) {
                values.put("reportingYear", report.getPeriodYear());
            } else if (report.getAccountingPeriod() != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?<!\\d)(20\\d{2}|19\\d{2})(?!\\d)").matcher(report.getAccountingPeriod());
                if (m.find()) {
                    try {
                        values.put("reportingYear", Integer.parseInt(m.group(1)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        if (values.get("outputQuantity") == null && report.getOutputQuantity() != null) {
            values.put("outputQuantity", report.getOutputQuantity());
        }
        if (values.get("enterpriseName") == null && report.getEnterpriseId() != null) {
            enterpriseRepository.findById(report.getEnterpriseId())
                    .ifPresent(ent -> values.put("enterpriseName", ent.getEnterpriseName()));
        }

        return values;
    }

    /**
     * 生成指定类型的国标填报模板。
     *
     * @param type 模板类型代码（逐字 {@code POWGEN_25} / {@code POWERGRID_9}）
     * @return xlsx 字节流
     * @throws CarbonException 类型未知（3003）
     */
    public byte[] generateTemplate(String type) {
        TemplateType templateType = TemplateType.fromCode(type);
        log.info("Generate carbon template: type={}", templateType.name());
        return TemplateGenerator.generate(templateType);
    }

    /**
     * 解析上传的模板并返回预览体。
     *
     * <p>解析有错时不进预览、不调用公式服务：{@code valid=false} 的响应只带错误清单，
     * {@code totalEmission} / {@code emissionData} / {@code suggestedMeta} 全部为 null。</p>
     *
     * @param file 上传的 xlsx 模板
     * @return 预览体（{@code valid=false} 也是正常业务结果）
     * @throws com.oaiss.chain.exception.BusinessException 文件安检失败（1001/1008/1011）
     * @throws CarbonException 模板无法识别或内容行数超限（3003）
     */
    public TemplatePreviewResponse importAndPreview(MultipartFile file) {
        byte[] bytes = ImportFileGuard.readAndValidate(file);
        TemplateType type = TemplateDetector.detect(bytes);
        TemplateParseResult result = TemplateParser.parse(bytes, type, unitConversionService);

        log.info("Template import preview: file={}, type={}, rows={}, errors={}",
                safeForLog(file.getOriginalFilename()), type.name(),
                result.rowCount(), result.totalErrors());

        if (!result.valid()) {
            return invalidPreview(type, result);
        }
        return switch (type) {
            case POWGEN_25 -> previewPowerGeneration(type, result);
            case POWERGRID_9 -> previewPowerGrid(type, result);
        };
    }

    private TemplatePreviewResponse invalidPreview(TemplateType type, TemplateParseResult result) {
        return TemplatePreviewResponse.builder()
                .valid(false)
                .templateType(type.name())
                .rowCount(result.rowCount())
                .totalEmission(null)
                .errors(result.errors())
                .totalErrors(result.totalErrors())
                .truncated(result.truncated())
                .emissionData(null)
                .suggestedMeta(null)
                .netElectricityNegative(false)
                .build();
    }

    private TemplatePreviewResponse previewPowerGeneration(TemplateType type, TemplateParseResult result) {
        PowerGenerationCalculationRequest request =
                (PowerGenerationCalculationRequest) result.request();
        PowerGenerationCalculationResponse response =
                powerGenerationFormulaService.calculate(request);

        BigDecimal outputQuantity = parseOutputQuantity(result.extraValues());
        String emissionData = EmissionDataMapper.mapPowerGeneration(
                request, response, objectMapper, outputQuantity);
        BigDecimal totalEmission = EmissionDataValidator.validateAndParse(emissionData, objectMapper)[3];

        Map<String, Object> suggestedMeta = buildSuggestedMeta(
                type, request.getReportingYear(), request.getEnterpriseName(),
                outputQuantity, false);
        return validPreview(type, result, totalEmission, emissionData, suggestedMeta, false);
    }

    private TemplatePreviewResponse previewPowerGrid(TemplateType type, TemplateParseResult result) {
        PowerGridCalculationRequest request = (PowerGridCalculationRequest) result.request();
        PowerGridCalculationResponse response = powerGridFormulaService.calculate(request);

        BigDecimal outputQuantity = parseOutputQuantity(result.extraValues());
        String emissionData = EmissionDataMapper.mapPowerGrid(
                request, response, objectMapper, outputQuantity);
        BigDecimal totalEmission = EmissionDataValidator.validateAndParse(emissionData, objectMapper)[3];

        boolean netElectricityNegative = Boolean.TRUE.equals(response.getNetElectricityNegative());
        Map<String, Object> suggestedMeta = buildSuggestedMeta(
                type, request.getReportingYear(), request.getEnterpriseName(),
                outputQuantity, netElectricityNegative);
        return validPreview(type, result, totalEmission, emissionData, suggestedMeta,
                netElectricityNegative);
    }

    private TemplatePreviewResponse validPreview(TemplateType type, TemplateParseResult result,
                                                 BigDecimal totalEmission, String emissionData,
                                                 Map<String, Object> suggestedMeta,
                                                 boolean netElectricityNegative) {
        return TemplatePreviewResponse.builder()
                .valid(true)
                .templateType(type.name())
                .rowCount(result.rowCount())
                .totalEmission(totalEmission)
                .errors(result.errors())
                .totalErrors(0)
                .truncated(false)
                .emissionData(emissionData)
                .suggestedMeta(suggestedMeta)
                .netElectricityNegative(netElectricityNegative)
                .build();
    }

    /**
     * 组装前端新建报告表单的预填值（D-04，与 {@code CarbonFormulaCalculator.vue} 对齐）。
     *
     * <p>{@code outputQuantity} 必须转成数值：{@code extraValues} 是
     * {@code Map<String, String>}，原样塞进去会让前端收到字符串，
     * 而 {@code createReport} 的该字段是 {@code BigDecimal}（WARNING 6 的后端一侧）。</p>
     */
    private Map<String, Object> buildSuggestedMeta(TemplateType type,
                                                   Integer reportingYear,
                                                   String enterpriseName,
                                                   BigDecimal outputQuantity,
                                                   boolean netElectricityNegative) {
        if (reportingYear == null) {
            throw CarbonException.dataFormatError("模板缺少核算年份，无法生成预览元数据");
        }
        if (enterpriseName == null || enterpriseName.isBlank()) {
            throw CarbonException.dataFormatError("模板缺少企业名称，无法生成预览元数据");
        }

        boolean powerGeneration = type == TemplateType.POWGEN_25;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("accountingPeriod", reportingYear + "-Q4");
        meta.put("title", derivedTitle(enterpriseName, reportingYear, powerGeneration));
        meta.put("calculationMethod", powerGeneration
                ? "GB/T 32150-2015 发电企业25参数国标公式" + IMPORT_METHOD_SUFFIX
                : "GB/T 32150-2015 电网企业9参数国标公式" + IMPORT_METHOD_SUFFIX);

        // 模板未填发电量时不放该键，由前端要求企业补填 —— 不编造产量。
        if (outputQuantity != null) {
            meta.put("outputQuantity", outputQuantity);
        }
        meta.put("enterpriseName", enterpriseName);
        meta.put("reportingYear", reportingYear);
        if (!powerGeneration) {
            meta.put("netElectricityNegative", netElectricityNegative);
        }
        return meta;
    }

    /**
     * 派生报告标题，并保证它能通过 {@code CarbonReportRequest} 的标题校验。
     *
     * <p>标题是<b>派生值</b>，不是用户输入：企业名称超长或带 {@code <>} 时，
     * 让整个预览失败是错的交互——用户会以为模板填错了，实际错在派生规则。
     * 落库 DTO 的约束是 {@code @Size(max = 200)} + {@code ^[^<>]*$}，
     * 所以这里在源头就把派生结果裁到合法，使「预览 valid=true」与
     * 「建报告 200」始终一致（WR-07 的 title 一侧）。</p>
     *
     * <p>截断只砍企业名部分，年份与报告类型后缀必须完整保留——它们是标题的语义主体。
     * 企业名过长时以「…」收尾，提示此处被裁。</p>
     */
    private String derivedTitle(String enterpriseName, Integer reportingYear, boolean powerGeneration) {
        String suffix = " " + reportingYear + "年度"
                + (powerGeneration ? "火力发电碳核算报告" : "电网输配电碳核算报告");

        // 与 DTO 同源：先把尖括号换成全角（视觉几乎不变、语义不失），再按剩余预算裁企业名。
        String safeName = enterpriseName.replace('<', '＜').replace('>', '＞').trim();
        int budget = TITLE_MAX_LENGTH - suffix.length();
        if (safeName.length() > budget) {
            // budget - 1 留一个字符给省略号，避免裁成只剩后缀的结果
            safeName = budget > 1
                    ? safeName.substring(0, budget - 1) + "…"
                    : safeName.substring(0, Math.max(budget, 0));
        }
        return safeName + suffix;
    }

    /**
     * 把客户端提供的文件名清洗成可安全写入日志的形式（CWE-117 日志注入）。
     *
     * <p>文件名是完全受控于上传方的输入：一个叫 {@code a%0d%0aFAKE LOG LINE.xlsx}
     * 的文件会把 CR/LF 带进日志，伪造出独立的一行，污染审计与排障。
     * 这里剥掉所有控制字符（含 CR/LF/TAB）与换行类分隔符，并把长度截到
     * 与普通文件名相当，避免一条超长名字把日志刷屏。</p>
     *
     * <p>只影响日志，不影响业务：真正的文件名校验在 {@link com.oaiss.chain.excel.ImportFileGuard}
     * 里做（其中 {@code DANGEROUS_SUBSTRINGS} 只挡脚本扩展名，不负责控制字符）。</p>
     */
    private static String safeForLog(String filename) {
        if (filename == null) {
            return "<null>";
        }
        // \p{Cntrl} 覆盖 0x00-0x1F 与 0x7F，正是换行注入所依赖的全部字符
        String cleaned = filename.replaceAll("\\p{Cntrl}", "_");
        return cleaned.length() <= LOG_FILENAME_MAX_LENGTH
                ? cleaned
                : cleaned.substring(0, LOG_FILENAME_MAX_LENGTH) + "…";
    }

    /**
     * 把模板的 {@code outputQuantity} 原始文本转成数值。
     *
     * <p>解析器已对数值列做过校验；走到这里的转换失败意味着有人绕过了它，
     * 此时宁可拒绝，也不能把字符串塞进 {@code number | null} 的前端契约。</p>
     */
    private BigDecimal parseOutputQuantity(Map<String, String> extraValues) {
        String raw = extraValues.get("outputQuantity");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw CarbonException.dataFormatError(
                    "模板发电量（配额发放用）不是合法数字: " + raw);
        }
    }
}