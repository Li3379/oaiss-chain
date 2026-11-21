package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 数据来源声明（审核侧只读下发，REQ-S3-01(b) / D-22-07 / REQ-S3-04）。
 *
 * <p><b>为什么必须由后端下发：</b>Phase 19/20 把来源声明写进了
 * {@code emissionData.dataSource}，但审核侧 DTO 从未暴露它。若前端自己去解析
 * {@code emissionData}，就违反了本项目的既有原则「服务端无法证实就不放行」
 * ——审核员看到的会是企业原文，而不是服务端确认过的形状；且它与签名载荷的口径
 * 无法保证同源。本 DTO 由 {@code CarbonService} 在服务端解析后下发。</p>
 *
 * <p><b>判据是 {@code type}，不是 {@code voucherNo}：</b>D-22-08 要求「未声明来源」的
 * 判据落在来源类型上。只填了凭证编号、没选来源类型的对象不是一个可判定的声明
 * （与 {@code CarbonService#readDataSourceNode} 的验签口径逐字一致），
 * 此时整个 DTO 为 {@code null}。反过来，<b>不得</b>因为 {@code voucherNo} 为空
 * 就判定「未声明」——「已声明但没填凭证号」是合法且必须与前者区分开的状态。</p>
 *
 * <p>未声明时为 {@code null}；本 DTO 本身不承载「未声明」这个事实的表达，
 * 那由前端按 null 渲染中性 chip（禁止渲染「未知来源 / 来源不明」）。</p>
 *
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DataSourceDeclarationDto {

    /**
     * 来源类型枚举值：{@code METERED} / {@code OFFICIAL_DEFAULT} / {@code THIRD_PARTY_REPORT}。
     *
     * <p>取值为空即视为「未声明」，{@code CarbonService} 不会构造出 type 为空的实例。</p>
     */
    private String type;

    /** 凭证编号（零格式校验，可任意长；缺失为 null） */
    private String voucherNo;

    /** 签发机构（缺失为 null） */
    private String issuer;

    /** 签发日期（原样字符串，缺失为 null） */
    private String issuedOn;
}
