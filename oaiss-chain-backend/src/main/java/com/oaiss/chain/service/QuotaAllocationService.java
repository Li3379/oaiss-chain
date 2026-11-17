package com.oaiss.chain.service;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.IndustryBenchmark;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.enums.AllocationStateEnum;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.IndustryBenchmarkRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.QuotaTransactionRepository;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

/**
 * 碳配额发放服务。
 *
 * <p>把原始需求中「排放强度低于行业基准的企业获得可交易盈余」这条机制落地：
 * <pre>
 * 报告审核通过
 *   → 校验（基准值存在？产量 &gt; 0？机组类型已选？）
 *   → 配额 = 发电量 × 基准值
 *   → 只写入报告的 quotaAllocatedAmount（不进企业余额，见下）
 *   → 实排 &lt; 配额 → 盈余换算成碳币发放
 * </pre>
 *
 * <p><b>配额只算不发，不进企业余额。</b>余额由 {@code quota_account} 承载，
 * 唯一写入口是 {@code QuotaLedgerService}。本类对余额只有一处<b>读</b>：
 * {@link #allocateForReport} 里的 {@code used} 快照（审计用）。
 *
 * <p><b>三段式时序（关键）</b>：所有可能失败的校验必须发生在**上链之前**。
 * 因为上链是不可逆的外部写入，若校验在上链之后失败，事务回滚会把 DB 的 txHash
 * 清掉但链上记录仍在，之后重试会被链码 {@code report already exists} 硬拒，
 * 报告永久卡死、配额永远发不出去。Mock 模式下上链恒成功，这个缺陷在测试里看不见。
 *
 * <p><b>幂等三态</b>：不能只靠 {@code quotaAllocatedAmount} 非空判断——那样
 * 「冲正后重发」会被短路。必须用 {@link AllocationStateEnum} 区分
 * 已发放 / 已冲正 / 待重发。
 *
 * <p><b>本类只有一条活路径：{@link #allocateForReport}</b>。
 * 2026-11-03「配额只算不发」之后，配额不再进入企业余额，因此「收回一批已发放的配额」
 * 在物理上已无对象。原先的「配额冲正」方法在它不再有意义之后仍会无条件减
 * {@code quota_account.tradable / total}——没加过的配额被减掉，是资产错账。
 * 该冲正方法与其 {@code POST /admin/quota/{id}/…-retry} 端点已随 REQ-D4-04
 * 在 Phase 18 整体删除；报告驳回时的回收对象是<b>碳币</b>，由
 * {@code CarbonService.revokeQuotaQuietly → CarbonCoinService.clawbackForReport} 承担。
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuotaAllocationService {

    /** 配额精度：与 {@code quota_account.total/used/tradable/frozen} 的 DECIMAL(15,4) 一致 */
    private static final int QUOTA_SCALE = 4;

    private final CarbonReportRepository reportRepository;
    private final EnterpriseRepository enterpriseRepository;
    private final IndustryBenchmarkRepository benchmarkRepository;
    private final QuotaTransactionRepository quotaTransactionRepository;
    private final QuotaAccountRepository quotaAccountRepository;

    /**
     * 盈余判定。
     */
    public enum Judgement {
        /** 配额 > 实排，有盈余可卖 */
        SURPLUS,
        /** 配额 < 实排，需要购买 */
        SHORTFALL,
        /** 无法判定（范围一排放缺失） */
        UNDETERMINED
    }

    /**
     * 发放结果。
     */
    @Getter
    @Builder
    public static class AllocationResult {
        /** 关联报告ID */
        private final Long reportId;
        /** 本次发放的配额量 */
        private final BigDecimal quotaAmount;
        /** 报告的范围一直接排放（可能为 null） */
        private final BigDecimal scope1Emission;
        /** 盈余（正）或缺口（负）；无法判定时为 null */
        private final BigDecimal surplusOrGap;
        /** 判定结论 */
        private final Judgement judgement;
        /** 是否因幂等而跳过实际发放 */
        private final boolean idempotentSkip;
    }

    /**
     * 为报告发放配额。
     *
     * <p>前置校验全部在此之前完成（由调用方 {@code CarbonService} 保证），
     * 本方法内仍做防御性校验——它也会被重试端点直接调用。
     *
     * @param reportId  报告ID
     * @param auditorId 触发人（审核员或管理员）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public AllocationResult allocateForReport(Long reportId, Long auditorId) {
        CarbonReport report = reportRepository.findByIdAndDeletedFalse(reportId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "碳报告不存在: " + reportId));

        // ---- 幂等：已发放直接返回既有结果 ----
        AllocationStateEnum state = AllocationStateEnum.fromCode(report.getAllocationState());
        if (state != null && state.isAllocated()) {
            if (log.isInfoEnabled()) {
                log.info("[QUOTA] 报告 {} 已发放过配额 {}，幂等跳过", reportId, report.getQuotaAllocatedAmount());
            }
            return buildResult(report, report.getQuotaAllocatedAmount(), true);
        }

        // ---- 防御性校验 ----
        validatePrerequisites(report);

        // ---- 算配额 ----
        String industryCode = IndustryBenchmark.INDUSTRY_POWER;
        String unitType = report.getUnitType();
        Integer year = report.getPeriodYear();

        IndustryBenchmark benchmark = benchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        industryCode, unitType, year, IndustryBenchmark.KIND_GENERATION)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        String.format("缺少基准值：行业=%s，机组类型=%s，年度=%d。"
                                        + "请管理员先在系统配置中录入该年度的行业基准值。",
                                industryCode, unitType, year)));

        BigDecimal quota = report.getOutputQuantity()
                .multiply(benchmark.getBenchmarkValue())
                .setScale(QUOTA_SCALE, RoundingMode.HALF_UP);

        if (quota.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "计算出的配额必须为正数，实际: " + quota.toPlainString());
        }

        // ---- 记录发放前的 used 快照（审计用：事后要能回答「发放那一刻用了多少」）----
        // 企业存在性校验保留：报告关联不存在的企业属数据不一致，必须报错而非静默发放
        enterpriseRepository.findById(report.getEnterpriseId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "企业不存在: " + report.getEnterpriseId()));
        // 余额读 quota_account（enterprise 的四个余额列已在 Phase 17 从 V1 删除）。
        // account == null 表示该企业从未有过配额账户，等价于 used=0——合法初始状态。
        QuotaAccount account = quotaAccountRepository
                .findByEnterpriseIdAndDeletedFalse(report.getEnterpriseId())
                .orElse(null);
        BigDecimal usedSnapshot = account == null ? BigDecimal.ZERO : nz(account.getUsed());

        // ---- 配额只算不发 ----
        //
        // 2026-11-03 语义变更：配额从「企业资产」改为「计算基准」。
        // 原来这里调 quotaLedgerService.increaseForReport 把配额加进企业
        // 的可交易余额；现在配额只写入报告的
        // quotaAllocatedAmount 供审计与盈余计算，**不进企业余额**。
        //
        // 原因：碳币已按盈余 1:1 发放（CarbonCoinService.issueForReport）。
        // 若配额仍进可交易余额，同一吨盈余就会变成两份可花费资产。
        //
        // 保留 allocationState / allocationSeq：它们仍是「该报告是否已结算」
        // 的幂等真相源，冲正与重发都依赖。
        long priorAllocations = quotaTransactionRepository
                .countByRelatedReportIdAndAllocationSeqIsNotNull(reportId);
        int seq = (int) priorAllocations + 1;

        // ---- 更新报告状态（幂等真相源）----
        report.setQuotaAllocatedAmount(quota);
        report.setQuotaUsedSnapshot(usedSnapshot);
        report.setAllocationState(AllocationStateEnum.ALLOCATED.getCode());
        report.setAllocationSeq(seq);
        reportRepository.save(report);

        // 参数含 toPlainString() 等调用，无论日志级别都会求值；
        // 加守卫既满足 PMD GuardLogStatement，也避免高频路径上的无谓字符串化。
        if (log.isInfoEnabled()) {
            log.info("[QUOTA] 报告 {} 计算配额 {} 吨（{} × {}，机组类型 {}，年度 {}，序号 {}），配额只算不发",
                    reportId, quota.toPlainString(), report.getOutputQuantity().toPlainString(),
                    benchmark.getBenchmarkValue().toPlainString(), unitType, year, seq);
        }

        return buildResult(report, quota, false);
    }

    /**
     * 前置校验——**必须在任何写入（含上链）之前调用**。
     *
     * <p>抛出的异常会让审核失败、报告退回待审，而非留一个「审过了但没发配额」的半成品。
     */
    public void validatePrerequisites(CarbonReport report) {
        if (report.getOutputQuantity() == null
                || report.getOutputQuantity().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "发电量（产量）缺失或非正数，无法计算配额。请在报告中补填发电量后重新提交。");
        }
        if (report.getUnitType() == null || report.getUnitType().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "机组类型未选择，无法确定适用基准值。请补选机组类型（I/II/III/IV）后重新提交。");
        }
        if (report.getPeriodYear() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "核算年度缺失，无法确定适用基准值。请填写规范的核算周期（如 2026-Q1）。");
        }
        if (report.getEnterpriseId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报告未关联企业");
        }
    }

    // ==================== 内部方法 ====================

    /**
     * 纯函数：由「已发放配额量」与报告自身的范围一排放算出盈余判定。
     *
     * <p>抽成 static 是因为它要同时服务两条路径——
     * {@link #allocateForReport} 的返回值和 {@code CarbonService.toResponse} 的响应组装。
     * 后者每渲染一份报告就会调一次，绝不能为了算判定再查一遍库（列表页会变成 N+1）。
     */
    static AllocationResult judge(BigDecimal quota, BigDecimal scope1, Long reportId, boolean skip) {
        Judgement judgement;
        BigDecimal surplusOrGap;

        if (scope1 == null) {
            // 范围一缺失时不能默认"无盈余"——那会把无法判定说成有盈余
            judgement = Judgement.UNDETERMINED;
            surplusOrGap = null;
        } else {
            surplusOrGap = quota.subtract(scope1).setScale(QUOTA_SCALE, RoundingMode.HALF_UP);
            judgement = surplusOrGap.compareTo(BigDecimal.ZERO) >= 0
                    ? Judgement.SURPLUS : Judgement.SHORTFALL;
        }

        return AllocationResult.builder()
                .reportId(reportId)
                .quotaAmount(quota)
                .scope1Emission(scope1)
                .surplusOrGap(surplusOrGap)
                .judgement(judgement)
                .idempotentSkip(skip)
                .build();
    }

    private AllocationResult buildResult(CarbonReport report, BigDecimal quota, boolean skip) {
        return judge(quota, report.getScope1Emission(), report.getId(), skip);
    }

    /** null 安全的 BigDecimal 取值：{@code null} 视作零 */
    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /**
     * 查询某报告的盈余判定（不触发发放）。
     */
    @Transactional(readOnly = true)
    public Optional<Judgement> peekJudgement(Long reportId) {
        return reportRepository.findByIdAndDeletedFalse(reportId)
                .filter(r -> r.getQuotaAllocatedAmount() != null)
                .map(r -> buildResult(r, r.getQuotaAllocatedAmount(), true).getJudgement());
    }
}