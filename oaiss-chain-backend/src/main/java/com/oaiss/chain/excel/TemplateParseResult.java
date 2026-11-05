package com.oaiss.chain.excel;

import com.oaiss.chain.dto.ImportErrorItem;

import java.util.List;
import java.util.Map;

/**
 * 模板解析结果：结构化 DTO + 完整错误清单 + 数据行统计。
 *
 * <p>本 record 是解析层唯一输出，09-04 的 {@code CarbonTemplateService} 直接消费：
 * <ul>
 *   <li>{@code request} 是 {@code PowerGenerationCalculationRequest} 或
 *       {@code PowerGridCalculationRequest}（由 {@code templateType} 决定），可直接送入公式服务；</li>
 *   <li>{@code extraValues} 承载不进 DTO 的列（当前只有 {@code outputQuantity}，
 *       它用于配额发放而非国标公式）；</li>
 *   <li>{@code rowCount} 是解析到的<b>非空数据行数</b>（整行空白的行已跳过），
 *       预览体直接使用它，不要从别处推算。</li>
 * </ul>
 *
 * @param templateType 模板类型
 * @param request      解析出的 Request DTO（{@code Object}，避免为两套模板引入继承层级）
 * @param extraValues  不进 DTO 的列（key → 原始文本）
 * @param errors       ≤50 条错误明细
 * @param totalErrors  真实错误总数（不受明细上限截断）
 * @param rowCount     非空数据行数
 * @author OAISS Team
 */
public record TemplateParseResult(
        TemplateType templateType,
        Object request,
        Map<String, String> extraValues,
        List<ImportErrorItem> errors,
        int totalErrors,
        int rowCount) {

    public TemplateParseResult {
        extraValues = extraValues == null ? Map.of() : Map.copyOf(extraValues);
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    /**
     * 解析是否完全通过（没有错误）。
     */
    public boolean valid() {
        return errors.isEmpty() && totalErrors == 0;
    }

    /**
     * 错误明细是否被 50 条上限截断。
     */
    public boolean truncated() {
        return totalErrors > errors.size();
    }
}