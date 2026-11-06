package com.oaiss.chain.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 年度缺口规划请求。
 *
 * <p><b>刻意不含 enterpriseId</b>：企业身份只从 JWT 的 currentUser 解析，
 * 请求体无法指定他人企业（T-12-01 的边界所在）。</p>
 *
 * @author OAISS Team
 */
@Data
public class EmissionGapPlanRequest {

    /**
     * 预测月数（默认 12，范围 1-12）。
     *
     * <p>上界 12 与 {@code CarbonPredictionService} 的 horizon = months × 30 一致；
     * 前端页面输入框允许 1-24，调用前须自行钳制到 12。</p>
     */
    @Min(value = 1, message = "预测月数不能小于1")
    @Max(value = 12, message = "预测月数不能大于12")
    private Integer predictMonths = 12;
}