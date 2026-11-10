package com.oaiss.chain.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 碳排放预测请求
 *
 * @author OAISS Team
 */
@Data
public class CarbonPredictionRequest {

    /**
     * 目标企业ID，可选。
     *
     * <p><b>契约：</b>ENTERPRISE 角色的实际取数企业恒由 JWT 关联企业覆盖，请求体值被忽略
     * （D-04 归属边界）；仅 ADMIN 生效。ADMIN 省略该字段时由控制器返回 1001，
     * 不会以 null 进入仓储查询。</p>
     */
    private Long enterpriseId;

    /**
     * 预测月数（默认6，范围1-12）
     */
    @Min(value = 1, message = "预测月数不能小于1")
    @Max(value = 12, message = "预测月数不能大于12")
    private Integer predictMonths = 6;
}
