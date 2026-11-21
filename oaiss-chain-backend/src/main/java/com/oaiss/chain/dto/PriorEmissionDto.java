package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/**
 * 上期同一排放项（审核对照表的「排放报告(核查前)」列，REQ-S3-01 / UI-SPEC §S1.1）。
 *
 * <p><b>语义：</b>该企业上一期<b>非驳回</b>报告的同一组排放项。取数口径复用
 * {@code CarbonReportRepository#findPriorPeriodCandidates}（严格早于目标周期、
 * 排除被驳回的报告），取最近一份。找不到时整个 DTO 为 {@code null}。</p>
 *
 * <p><b>缺字段时的行为是契约的一部分：</b>前端在 {@code null} 时渲染 {@code 无上期}，
 * <b>不得补 0</b>。0 表示「上期确实没有这项排放」，与「没有上期报告」在业务上
 * 是两件事，用同一个值表达会让审核员无法区分（与 D-22-08 同一原则）。
 * 同理，某个单项为 {@code null} 时该行的「排放报告(核查前)」格也必须渲染
 * {@code 无上期}，而不是把整行从表里去掉——表格的存在本身告诉审核员
 * 「这里本该有对比」。</p>
 *
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PriorEmissionDto {

    /** 上期报告编号 */
    private String reportNo;

    /** 上期核算周期（人类可读，如 {@code 2025-Q2} / {@code 2025}） */
    private String accountingPeriod;

    /** 上期范围一排放量；该报告未申报时为 null */
    private BigDecimal scope1Emission;

    /** 上期范围二排放量；该报告未申报时为 null */
    private BigDecimal scope2Emission;

    /** 上期范围三排放量；该报告未申报时为 null */
    private BigDecimal scope3Emission;

    /** 上期排放总量；该报告未填报时为 null */
    private BigDecimal totalEmission;
}
