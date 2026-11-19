package com.oaiss.chain.dto;

import lombok.Data;

/**
 * 签发企业准入证书请求体（可选）。
 *
 * <p><b>一、请求体本身是可选的。</b>控制器以
 * {@code @RequestBody(required = false)} 接收，存量调用方（不发送任何 body）
 * 的行为必须逐字不变——证书照发，企业类别保持原值。</p>
 *
 * <p><b>二、取值只允许 {@code POWER_GEN} / {@code POWER_GRID}。</b>
 * 为 {@code null} 或空串时表示「不改类别」；其他取值由
 * {@code EnterpriseQualificationService.issueCertificate} 在落库前拒绝
 * （{@code error.admission.invalidCategory}）。</p>
 *
 * <p><b>三、刻意不加 {@code @NotBlank} / {@code @Pattern}。</b>
 * 缺省必须合法（D-20-01 的向后兼容口径），校验放在服务层是为了让「非法值」
 * 在证书保存之前抛错，而不是被 Bean Validation 挡在控制器入口——
 * 两种位置对存量调用方等价，但服务层校验与 T-20-03 的原子性要求同处一处，
 * 便于后续调用方（如批量签发）复用同一规则。</p>
 *
 * @author OAISS Team
 */
@Data
public class EnterpriseAdmissionIssueRequest {

    /** 企业类别：POWER_GEN（发电）/ POWER_GRID（电网）；null 或空串表示保持原值 */
    private String enterpriseCategory;
}
