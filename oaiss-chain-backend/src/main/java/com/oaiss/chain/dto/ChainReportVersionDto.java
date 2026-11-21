package com.oaiss.chain.dto;

import lombok.Builder;
import lombok.Data;

/**
 * 链上某一版报告快照的「最低披露」视图（REQ-S4-05 / D-22-05）。
 *
 * <p><b>为什么字段这么少：</b>这不是链上记录的镜像，而是给企业详情页「上链履历」表格用的
 * 五列数据。链上快照里还有 {@code enterpriseId} / {@code signature} / {@code data} /
 * {@code status} 等等，全部不在这里——多一个字段就多一个被渲染的机会，
 * 而企业端（{@code /enterprise/reports/:id} 是 ENTERPRISE-only 路由）不该看到它们。</p>
 *
 * <p><b>交易哈希连字段都不留（T-22-12 / Phase 8 R1 / T-10-03）：</b>
 * 企业端不得暴露任何交易哈希。把它排除在类型之外，比在模板里写「不要渲染它」
 * 更强——后者靠人记住，前者让泄露在编译期就不可能。同样的理由，
 * 这里不含 {@code reportId}：履历的归属由外层请求决定，逐行重复主键没有收益。</p>
 *
 * @author OAISS Team
 */
@Data
@Builder
public class ChainReportVersionDto {

    /**
     * 上链时间。链码写入的是 RFC3339 时间串，原样透传由前端格式化。
     *
     * <p>v1 老记录也有这个字段（{@code CreatedAt}），因此它不可空。</p>
     */
    private String createdAt;

    /** 核算周期，如 {@code 2026-Q1}。v1 老记录没有，为 null */
    private String accountingPeriod;

    /** 总排放量（tCO2e），字符串保精度。v1 老记录没有，为 null */
    private String totalEmission;

    /** 范围一排放量。v1 老记录没有，为 null */
    private String scope1Emission;

    /** 范围二排放量。v1 老记录没有，为 null */
    private String scope2Emission;

    /** 范围三排放量。v1 老记录没有，为 null */
    private String scope3Emission;

    /**
     * 快照版本：{@code "v1"} 或 {@code "v2"}。
     *
     * <p>链码对 v1 记录显式标注 {@code "v1"}（否则 {@code json.Unmarshal} 会静默丢弃
     * v2 字段，调用方拿到「看起来合法但金额为空」的记录）。前端据此渲染
     * {@code chainHistory.schemaV1} / {@code schemaV2}，未知值原样显示。</p>
     */
    private String schemaVersion;
}
