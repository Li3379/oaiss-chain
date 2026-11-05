package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 模板导入预览响应体。
 *
 * <p><b>语义（A5 / D-04）：</b>{@code valid=false} 是<b>业务结果</b>，不是请求错误 ——
 * 文件本身格式合法、能被识别，只是内容需要企业修正。端点因此返回 HTTP 200 +
 * {@code ApiResponse.success(preview)}，与 {@link BatchCertifyResponse} 的
 * 「整体成功、部分失败」同属一类。<b>前端不得把它当成网络失败处理。</b></p>
 *
 * <p>{@code valid=false} 时 {@code totalEmission} / {@code emissionData} /
 * {@code suggestedMeta} 为 null，企业看到的是逐单元格错误清单，而不是一份
 * 「排放量为 0」的假报告。</p>
 *
 * <p>{@code valid=true} 时 {@code errors} 为空数组，{@code emissionData} 可直接回传
 * 到既有 {@code POST /carbon/reports} 落库；服务端会重跑
 * {@code EmissionDataValidator.validateAndParse} 重算四列，预览与落库因此不可能分裂。</p>
 *
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TemplatePreviewResponse {

    /** 解析与计算是否全部通过；false 是业务结果，端点仍返回 HTTP 200。 */
    private boolean valid;

    /** 识别出的模板类型：{@code POWGEN_25} / {@code POWERGRID_9}。 */
    private String templateType;

    /** 解析到的非空数据行数（整行空白的行已跳过）。 */
    private int rowCount;

    /** 计算出的总排放量 (tCO2)；{@code valid=false} 时为 null。 */
    private BigDecimal totalEmission;

    /** 逐单元格错误明细，最多 50 条；{@code valid=true} 时为空数组。 */
    private List<ImportErrorItem> errors;

    /** 真实错误总数（不受 50 条明细上限截断）。 */
    private int totalErrors;

    /** 明细是否因 50 条上限被截断（{@code totalErrors > errors.size()}）。 */
    private boolean truncated;

    /** 可直接落库的 emissionData JSON 字符串；{@code valid=false} 时为 null。 */
    private String emissionData;

    /**
     * 供前端预填新建表单的元数据：
     * {@code accountingPeriod} / {@code title} / {@code calculationMethod} /
     * {@code outputQuantity}（数值型）/ {@code enterpriseName} / {@code reportingYear}，
     * 电网另带 {@code netElectricityNegative}。
     */
    private Map<String, Object> suggestedMeta;

    /**
     * 净电量是否为负（仅电网模板有意义）。
     *
     * <p>该标志只用于前端显式提示「售电大于供电、请核对电量口径」，
     * <b>不写入</b> emissionData —— 它不是核算数据，写进去会让构成清单多一个无意义键。</p>
     */
    private boolean netElectricityNegative;
}